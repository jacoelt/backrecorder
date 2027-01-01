package com.backrecorderapp.data.cloud

import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import com.backrecorderapp.BackRecorderApp
import com.backrecorderapp.R
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.CloudUploadMode
import com.backrecorderapp.data.segment.SegmentManager
import com.backrecorderapp.di.IoDispatcher
import com.backrecorderapp.diagnostics.CrashReporter
import com.backrecorderapp.domain.GateResult
import com.backrecorderapp.domain.SubscriptionGate
import com.backrecorderapp.notification.mainActivityPendingIntent
import com.google.api.client.http.HttpResponseException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CloudSyncManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val driveCloudStorage: DriveCloudStorage,
    private val segmentManager: SegmentManager,
    private val appPreferences: AppPreferences,
    private val subscriptionGate: SubscriptionGate,
    private val crashReporter: CrashReporter,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) {
    companion object {
        private const val TAG = "CloudSyncManager"
        private const val SYNC_INTERVAL_MS = 30_000L // Check every 30 seconds
        private const val RECOVERY_NOTIFICATION_ID = 100
        private const val STALE_THRESHOLD_HOURS = 1L
        private const val STALE_GAP_THRESHOLD_HOURS = 12L
        private const val HOUR_MS = 60 * 60 * 1000L

        /**
         * Uploading is capped per tick so a full 24h backlog (~1440 segments, ~1 GB) drains over
         * several passes instead of one uninterruptible run that ignores every later cancellation
         * and transport change. At 20 per 30s a full backlog still clears in well under two hours,
         * far inside the 72h age limit.
         */
        private const val MAX_UPLOADS_PER_TICK = 20

        /**
         * Recovery moves are two requests each and run before the tick's uploads, so this bounds
         * how long a large recovery holds fresh segments back (#288).
         */
        private const val MAX_RECOVERY_MOVES_PER_TICK = 50

        /**
         * Cleanup paginates the whole staging folder, which is far too expensive to repeat every
         * 30s just to find the ~1 file per minute that ages out of the buffer.
         */
        private const val CLEANUP_EVERY_N_TICKS = 30

        /** Doubling per consecutive failure, up to this many doublings. */
        private const val MAX_BACKOFF_SHIFT = 5
        private const val MAX_BACKOFF_MS = 15 * 60 * 1000L
    }

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    /**
     * Atomic because `startSync()` is reachable from the main thread (Settings) and from
     * Dispatchers.IO (app launch) at once. A plain read-cancel-write let both callers see the
     * same old job, orphaning one loop that kept hitting Drive and that `stopSync()` could no
     * longer reach.
     */
    private val syncJob = AtomicReference<Job?>(null)

    /** SimpleDateFormat is not thread-safe, so it is per-instance and only touched by the loop. */
    private val recoveryDateFormat = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US)

    private val _recoveryMessage = MutableStateFlow<String?>(null)
    val recoveryMessage: StateFlow<String?> = _recoveryMessage.asStateFlow()

    private val _needsReauth = MutableStateFlow(false)

    /** True once Drive rejected our credentials and the user has to grant access again. */
    val needsReauth: StateFlow<Boolean> = _needsReauth.asStateFlow()

    private val _storageFull = MutableStateFlow(false)

    /**
     * True once Drive reports the account is out of space. Unlike throttling this cannot clear on
     * its own, so it is surfaced rather than quietly retried - otherwise uploads stop for good
     * while the buffer keeps evicting recordings that were never backed up.
     */
    val storageFull: StateFlow<Boolean> = _storageFull.asStateFlow()

    fun startSync() {
        // Started lazily so the reference swap happens first: launching eagerly let a concurrent
        // stopSync() clear the reference while this job was already running, leaving a loop that
        // nothing could ever cancel.
        val job = scope.launch(start = CoroutineStart.LAZY) { runSyncLoop() }
        syncJob.getAndSet(job)?.cancel()
        if (syncJob.get() === job) job.start() else job.cancel()
    }

    fun stopSync() {
        syncJob.getAndSet(null)?.let { job ->
            job.cancel()
            // Otherwise a release log's last word stays "gates passed; syncing" after a disconnect.
            Log.w(TAG, "Cloud sync stopped")
        }
        // Nothing is going to clear these later: without a running loop they would keep stale
        // prompts on screen for an account the user has already disconnected.
        _needsReauth.value = false
        _storageFull.value = false
        _recoveryMessage.value = null
    }

    /** Called once the user has re-granted access, so the prompt clears without waiting a tick. */
    fun onAuthorizationRestored() {
        _needsReauth.value = false
    }

    private suspend fun CoroutineScope.runSyncLoop() {
        // The stale scan runs once per authorized session. It is deliberately NOT reset when the
        // network drops or the mode changes - only when the grant does - because stale files can
        // only appear at session start, and re-scanning on every connectivity flap costs a full
        // paginated listing each time.
        var staleScanDone = false
        var consecutiveFailures = 0
        var ticksSinceCleanup = CLEANUP_EVERY_N_TICKS
        // Local, not a field: a replaced loop can still be finishing a tick while its successor
        // starts, and shared state would let the two interleave their transition lines.
        val gateLog = GateTransitionLog()

        while (isActive) {
            var failed = false
            try {
                val mode = appPreferences.cloudUploadMode.first()

                if (canSyncNow(mode, gateLog)) {
                    if (!staleScanDone) {
                        driveCloudStorage.ensureFolderStructure()
                        val scan = handleStaleFiles()
                        staleScanDone = scan == StaleScan.DONE
                        if (staleScanDone) _needsReauth.value = false
                        // Only a recovery that moved nothing backs off. Uploads share this loop, so
                        // backing off between the batches of a working one would stall them too.
                        if (scan == StaleScan.STUCK) failed = true
                    }

                    syncPendingSegments(mode)

                    // Only safe once the stale scan completed: cleanup deletes on the same
                    // "older than the buffer" predicate as the recovery scan, so running it after
                    // a partial move would permanently delete exactly the files still queued to
                    // be rescued.
                    if (staleScanDone && ++ticksSinceCleanup >= CLEANUP_EVERY_N_TICKS) {
                        cleanupOldCloudSegments()
                        ticksSinceCleanup = 0
                    }
                    if (!failed) _storageFull.value = false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpResponseException) {
                failed = true
                when {
                    isQuotaExceeded(e) -> {
                        Log.w(TAG, "Drive is out of space; uploads are paused", e)
                        _storageFull.value = true
                    }
                    isAuthFailure(e) -> {
                        // Consent was revoked or the grant expired; uploads stay queued until the
                        // user reconnects, so surface it rather than retry forever.
                        Log.w(TAG, "Drive authorization needs to be renewed", e)
                        _needsReauth.value = true
                        staleScanDone = false
                    }
                    else -> Log.e(TAG, "Sync error", e)
                }
            } catch (e: Exception) {
                failed = true
                Log.e(TAG, "Sync error", e)
            }

            consecutiveFailures = if (failed) consecutiveFailures + 1 else 0
            delay(backoffMs(consecutiveFailures))
        }
    }

    /**
     * Cloud sync is premium, and this is the one place that enforces it - every entry point runs
     * through this loop, so the check cannot be forgotten at a new one.
     *
     * A blocked gate only skips the tick; it never writes the preference. At process start
     * billing has not answered yet and reports FREE for everyone, so persisting OFF here would
     * wipe a paying subscriber's configuration on every launch.
     */
    private suspend fun canSyncNow(mode: CloudUploadMode, gateLog: GateTransitionLog): Boolean {
        val refusal = syncRefusal(mode)
        gateLog.record(refusal)
        return refusal == null
    }

    private suspend fun syncRefusal(mode: CloudUploadMode): SyncRefusal? = when {
        mode == CloudUploadMode.OFF -> SyncRefusal.UPLOADS_OFF
        !subscriptionGate.statusResolved.value -> SyncRefusal.BILLING_UNRESOLVED
        subscriptionGate.checkCloudAccess() is GateResult.Blocked -> SyncRefusal.NOT_ENTITLED
        !driveCloudStorage.isInitialized -> SyncRefusal.DRIVE_NOT_AUTHORIZED
        // Cleanup and the stale scan paginate the whole staging folder, so they respect the
        // transport choice exactly as uploads do.
        !isNetworkAvailable(mode) -> SyncRefusal.NO_SUITABLE_NETWORK
        else -> null
    }

    /**
     * Logged on a change of reason, not per tick, and always on a loop's first evaluation - so a
     * restart that passes straight away still overwrites an earlier "paused" line. `Log.w` because
     * release strips everything below it (#107).
     */
    private inner class GateTransitionLog {
        private var evaluated = false
        private var last: SyncRefusal? = null

        fun record(refusal: SyncRefusal?) {
            if (evaluated && refusal == last) return
            evaluated = true
            last = refusal
            if (refusal == null) {
                Log.w(TAG, "Cloud sync gates passed; syncing")
                crashReporter.log("Cloud sync gates passed")
            } else {
                Log.w(TAG, "Cloud sync paused: ${refusal.name}")
                crashReporter.log("Cloud sync paused: ${refusal.name}")
                // The one refusal no user choice explains: the loop runs because uploads are on,
                // and the grant it needs is missing (the #80/#107 shape). The others are a setting,
                // the plan, the network, or billing not having answered yet at launch.
                if (refusal == SyncRefusal.DRIVE_NOT_AUTHORIZED) {
                    crashReporter.recordNonFatal(
                        IllegalStateException("Cloud sync paused: ${refusal.name}"),
                        "cloud_sync_refused"
                    )
                }
            }
        }
    }

    /**
     * Backs off after consecutive failures, so a Drive outage, a quota block or a dead grant does
     * not mean replaying the entire backlog every thirty seconds indefinitely.
     */
    internal fun backoffMs(consecutiveFailures: Int): Long {
        if (consecutiveFailures <= 0) return SYNC_INTERVAL_MS
        val shift = minOf(consecutiveFailures, MAX_BACKOFF_SHIFT)
        return minOf(SYNC_INTERVAL_MS shl shift, MAX_BACKOFF_MS)
    }

    private suspend fun syncPendingSegments(mode: CloudUploadMode) {
        val attempted = mutableSetOf<String>()

        while (attempted.size < MAX_UPLOADS_PER_TICK) {
            // The transport can change part-way through a long backlog: a Wi-Fi-only user who
            // walks out of range must not finish the queue over cellular.
            if (!isNetworkAvailable(mode)) return

            val segment = nextPendingUpload(attempted) ?: return
            attempted += segment.id

            val file = File(segment.filePath)
            if (!file.exists()) continue

            try {
                val cloudFileId = driveCloudStorage.uploadSegment(file)
                if (cloudFileId != null) {
                    // Non-cancellable: losing this write after the upload succeeded would leave
                    // an orphan on Drive and upload the same segment again next tick.
                    withContext(NonCancellable) {
                        segmentManager.markAsUploaded(segment.id, cloudFileId)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpResponseException) {
                // Auth and quota failures are not per-segment; let the loop flag or back off.
                if (isAuthFailure(e) || isRateLimited(e) || isQuotaExceeded(e)) throw e
                Log.e(TAG, "Failed to upload segment ${segment.id}", e)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to upload segment ${segment.id}", e)
                // Will retry on next cycle
            }
        }
    }

    /**
     * Alternates the newest and the oldest pending segment (#288). Oldest-first alone leaves a
     * fresh recording only on the phone until the whole backlog is up; newest-first alone lets
     * retention delete the oldest audio from the phone before its turn comes. Asked again for
     * every upload, so a segment completed mid-tick does not wait for the next one.
     */
    private suspend fun nextPendingUpload(attempted: Set<String>): SegmentEntity? =
        if (attempted.size % 2 == 0) {
            segmentManager.newestPendingUpload(attempted)
        } else {
            segmentManager.oldestPendingUpload(attempted)
        }

    private suspend fun cleanupOldCloudSegments() {
        val cloudFiles = driveCloudStorage.listStagingFiles()

        for (file in stagingFilesToPrune(cloudFiles, System.currentTimeMillis())) {
            try {
                driveCloudStorage.deleteFile(file.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpResponseException) {
                if (isAuthFailure(e) || isRateLimited(e) || isQuotaExceeded(e)) throw e
                Log.e(TAG, "Failed to delete an aged cloud file", e)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete an aged cloud file", e)
            }
        }
    }

    /**
     * Anything but [StaleScan.DONE] makes the caller run it again - and, critically, holds off
     * cleanup, which would otherwise delete exactly the files still waiting to be rescued.
     */
    private suspend fun handleStaleFiles(): StaleScan {
        val cloudFiles = driveCloudStorage.listStagingFiles()
        // A grant lost since the gate also lists as empty, and must not end a pending recovery.
        if (cloudFiles.isEmpty() && !driveCloudStorage.isInitialized) return StaleScan.IN_PROGRESS

        val now = System.currentTimeMillis()
        val ageCutoff = now - SegmentManager.MAX_SEGMENT_AGE_MS

        // Files past the 72h age limit (#239)
        val staleFiles = stagingFilesToPrune(cloudFiles, now)
        if (staleFiles.isEmpty()) {
            appPreferences.setPendingRecoveryFolder(null)
            return StaleScan.DONE
        }

        // Span and gap use min/max rather than first/last: the list is ordered by Drive, and a
        // single out-of-order entry would otherwise invert the span and force a false recovery.
        val oldest = staleFiles.minOf { it.recordedTime }
        val newest = staleFiles.maxOf { it.recordedTime }

        // Thresholds: more than an hour of audio outside the window, or the newest stale file
        // sitting more than 12h before the window starts.
        val staleSpanHours = (newest - oldest) / HOUR_MS
        val gapHours = (ageCutoff - newest) / HOUR_MS

        // An unfinished recovery stays one: its last batch can be too short a span to qualify on
        // its own, and would be deleted after the user was told it had been rescued.
        val existingFolder = appPreferences.pendingRecoveryFolder.first()
        val needsRecovery = existingFolder != null ||
            staleSpanHours >= STALE_THRESHOLD_HOURS || gapHours >= STALE_GAP_THRESHOLD_HOURS

        if (!needsRecovery) {
            // Few stale files, just delete them
            for (file in staleFiles) {
                try {
                    driveCloudStorage.deleteFile(file.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to delete a stale file", e)
                }
            }
            return StaleScan.DONE
        }

        // Reuse the folder from an interrupted run. A fresh timestamp each pass would scatter one
        // recording session across several folders, and only the last would be named to the user.
        val recoveryFolderName = existingFolder
            ?: "recovery_${recoveryDateFormat.format(Date(now))}".also {
                appPreferences.setPendingRecoveryFolder(it)
            }

        val batch = staleFiles.take(MAX_RECOVERY_MOVES_PER_TICK).map { it.id }
        // Auth and quota failures propagate: the loop must see them rather than have the move
        // silently abandoned with the scan marked complete.
        val handled = driveCloudStorage.moveToRecoveryFolder(batch, recoveryFolderName)

        if (handled == 0) {
            Log.e(TAG, "Recovery move for $recoveryFolderName moved nothing")
            return StaleScan.STUCK
        }

        // Announced once per folder, not once per pass: a resumed move must not re-fire a
        // high-priority notification and resurrect a banner the user already dismissed.
        if (existingFolder == null) {
            _recoveryMessage.value = context.getString(R.string.recovery_banner, recoveryFolderName)
            showRecoveryNotification(recoveryFolderName)
        }

        val complete = handled == batch.size && batch.size == staleFiles.size
        if (complete) appPreferences.setPendingRecoveryFolder(null)
        return if (complete) StaleScan.DONE else StaleScan.IN_PROGRESS
    }

    internal fun isAuthFailure(e: HttpResponseException): Boolean = isDriveAuthFailure(e)

    internal fun isRateLimited(e: HttpResponseException): Boolean = isDriveRateLimited(e)

    internal fun isQuotaExceeded(e: HttpResponseException): Boolean = isDriveQuotaExceeded(e)

    fun dismissRecoveryMessage() {
        _recoveryMessage.value = null
    }

    private fun showRecoveryNotification(recoveryFolderName: String) {
        val intent = mainActivityPendingIntent(context)

        val notification = NotificationCompat.Builder(context, BackRecorderApp.RECOVERY_CHANNEL_ID)
            .setContentTitle(context.getString(R.string.recovery_notification_title))
            .setContentText(context.getString(R.string.recovery_notification_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(intent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        val notificationManager = context.getSystemService(NotificationManager::class.java)
        notificationManager.notify(RECOVERY_NOTIFICATION_ID, notification)
    }

    private fun isNetworkAvailable(mode: CloudUploadMode): Boolean =
        isCloudNetworkAvailable(context, mode)
}

private enum class StaleScan { DONE, IN_PROGRESS, STUCK }

internal enum class SyncRefusal {
    UPLOADS_OFF,
    BILLING_UNRESOLVED,
    NOT_ENTITLED,
    DRIVE_NOT_AUTHORIZED,
    NO_SUITABLE_NETWORK,
}

/**
 * The staging files retention deletes (#239): those recorded more than
 * [SegmentManager.MAX_SEGMENT_AGE_MS] ago. Only the age rule, not the device's 24h-of-audio
 * budget: `staging` is found by name, so every install on the account shares it, and a file count
 * would have two recording phones evict each other's copies. Age is the recording time read from
 * the file's name, as the issue's rule says: a backlog uploaded days late would otherwise stay up
 * to 72h past its upload.
 */
internal fun stagingFilesToPrune(files: List<DriveFileInfo>, now: Long): List<DriveFileInfo> {
    val ageCutoff = now - SegmentManager.MAX_SEGMENT_AGE_MS
    return files.filter { it.recordedTime < ageCutoff }
}

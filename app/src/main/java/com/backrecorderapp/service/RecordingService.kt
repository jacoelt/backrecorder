package com.backrecorderapp.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.backrecorderapp.BackRecorderApp
import com.backrecorderapp.R
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.RecordingStopReason
import com.backrecorderapp.data.segment.SegmentManager
import com.backrecorderapp.data.waveform.WaveformRepository
import com.backrecorderapp.di.ApplicationScope
import com.backrecorderapp.diagnostics.CrashReporter
import com.backrecorderapp.notification.mainActivityPendingIntent
import com.backrecorderapp.retention.RetentionScheduler
import com.backrecorderapp.service.recorder.AudioRecorder
import com.backrecorderapp.service.recorder.AudioRecorderFactory
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject

/**
 * Thrown when a segment's recorder will not start, so the rotation loop can tell "this service can
 * no longer record" apart from the IO and database failures it is expected to shrug off (#48).
 */
class SegmentStartException(cause: Throwable) :
    IllegalStateException("Could not start recording a new segment", cause)

@AndroidEntryPoint
class RecordingService : Service() {

    companion object {
        private const val TAG = "RecordingService"
        private const val NOTIFICATION_ID = 1

        /** Distinct from [NOTIFICATION_ID]: the foreground notification is removed as we stop. */
        private const val FAILURE_NOTIFICATION_ID = 2
        /**
         * The notification's Stop action. Internal rather than private so an instrumented test can
         * drive the same intent the notification sends — nothing else reaches this branch.
         */
        internal const val ACTION_STOP = "com.backrecorderapp.STOP_RECORDING"

        /**
         * How long a failed start waits before stopping the service.
         *
         * `startForegroundService` obliges the service to reach the foreground, and tearing it
         * down in the same breath makes the framework raise
         * `ForegroundServiceDidNotStartInTimeException` and kill the process — observed within
         * 40 ms of the start on an API 35 emulator, which is exactly the window a recorder that
         * cannot open the microphone lands in. Letting the foreground start settle first turns a
         * crash into an orderly stop, and on an error path nobody notices the delay.
         */
        private const val FOREGROUND_SETTLE_MS = 1_000L

        /** Twice the samples a healthy segment produces, so only a stuck buffer is ever capped. */
        private const val MAX_AMPLITUDE_SAMPLES =
            (2 * SegmentManager.SEGMENT_DURATION_MS / WaveformRepository.SAMPLE_INTERVAL_MS).toInt()

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val flushCoordinator = FlushCoordinator()

        /**
         * Process-wide rather than per instance (#195). A stop can land while a rotation is inside
         * `recorder.stop()`, and `onDestroy` does not wait for it; a start right after brings up a
         * new instance whose first act is to tidy incomplete rows. With a lock of its own, that
         * tidy probed the old instance's half-written file, found no MOOV atom and discarded the
         * minute being closed. Sharing the lock makes it wait for that rotation; a close that runs
         * after the tidy finds its row already finalized and leaves it alone.
         */
        private val rotationMutex = Mutex()

        /**
         * Force the current in-progress segment to be finalized (MOOV atom written)
         * so it can be read by MediaExtractor. Suspends until the rotation completes.
         * Returns immediately if the service is not running.
         *
         * Throws [FlushAbandonedException] if the service is torn down before the
         * request can be served, so the caller gets an error rather than hanging.
         */
        suspend fun flushCurrentSegment() {
            if (!_isRunning.value) return
            flushCoordinator.requestFlush()
        }

        fun start(context: Context) {
            val intent = Intent(context, RecordingService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, RecordingService::class.java)
            context.stopService(intent)
        }
    }

    @Inject lateinit var segmentManager: SegmentManager
    @Inject lateinit var waveformRepository: WaveformRepository
    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var audioRecorderFactory: AudioRecorderFactory
    @Inject lateinit var crashReporter: CrashReporter
    @Inject lateinit var liveWaveform: LiveWaveform
    @Inject lateinit var retentionScheduler: RetentionScheduler

    /**
     * Where the open segment is closed from when the service stops (#62).
     *
     * It cannot be `serviceScope` — `onDestroy` cancels that — and it cannot be `onDestroy` itself,
     * which runs on the main thread and must never block. So the work is handed to a scope that
     * outlives the service and left to finish on its own.
     */
    @Inject @ApplicationScope lateinit var applicationScope: CoroutineScope

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Written by the rotation coroutine, read by the amplitude coroutine on another
     * `Dispatchers.Default` thread, and claimed by `onDestroy` on the main thread (#48).
     *
     * An `AtomicReference` rather than a `@Volatile` field: visibility alone is not enough,
     * because [stopCurrentRecording] has to read and clear as one step. See its KDoc.
     */
    private val audioRecorder = AtomicReference<AudioRecorder?>(null)

    private var currentSegment: SegmentEntity? = null
    private var currentWaveformFile: File? = null

    /** Always reached through [withAmplitudeBuffer]; never touched directly. */
    private val amplitudeBuffer = mutableListOf<Float>()
    private val amplitudeBufferLock = Any()

    /**
     * The segment [amplitudeBuffer] belongs to, as published to [liveWaveform] (#173). Guarded by
     * the buffer's lock, so a sample added by an amplitude coroutine that `onDestroy` could only
     * cancel, not join, is never published under a segment that has already been closed.
     */
    private var liveSegmentId: String? = null

    private var amplitudeJob: Job? = null
    private var rotationJob: Job? = null
    private var flushJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * Set at the very top of [onDestroy], before anything is cancelled, and read by
     * [startNewSegment] both before it opens a segment and again after it publishes the recorder.
     *
     * This is one half of the teardown handshake [onDestroy] describes — not a backstop for a
     * join, because teardown deliberately never joins.
     */
    @Volatile
    private var destroyed = false

    /**
     * The most recent `startId`, so a self-stop that loses a race against a fresh start does not
     * tear that start down: `stopSelf(startId)` is a no-op once a newer one has arrived.
     */
    @Volatile
    private var latestStartId = 0

    /**
     * Whether this instance has already brought a recording up, so a second start is a no-op
     * rather than a second recorder and a second rotation loop (#61).
     *
     * Set and read on the main thread in [onStartCommand], but cleared from a coroutine by
     * [stopBecauseRecordingFailed] — hence `@Volatile`. Clearing it there is what lets a start
     * that arrives during that path's settle delay bring the recording back up: `stopSelf` is a
     * no-op once a newer start has landed, so a service left with the guard still set would
     * survive and never record again, with nothing the user could do about it from the UI.
     */
    @Volatile
    private var recordingStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent?.action == ACTION_STOP) {
            // The write has to land *before* the stop, not alongside it. Launching it and calling
            // `stopSelf()` in the same breath left `onDestroy` free to cancel `serviceScope` out
            // from under the write, and the stake is high for a race nobody times: the user taps
            // Stop, reboots, and `BootReceiver` reads a stale `true` and starts recording again —
            // a recording they explicitly ended (#63). This mirrors the clear on the self-stop
            // path, which already awaits it before stopping.
            serviceScope.launch {
                clearCrashRecoveryFlag()
                recordUserStop()
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }

        // Unconditional, and before the duplicate-start guard below. `startForegroundService`
        // obliges *every* start — a redelivered `START_STICKY` intent included — to reach the
        // foreground, and a start that returns without doing so is killed by the framework with
        // `ForegroundServiceDidNotStartInTimeException`. Calling it again while already in the
        // foreground only refreshes the notification.
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            createNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )

        // A second start must not bring up a second recording. `startRecordingLoop()` used to run
        // unconditionally, so a double tap — `MainViewModel.toggleRecording` reads `isRecording`,
        // which lags `RecordingService.isRunning` — or `BootReceiver` racing an app-initiated
        // start opened another recorder over the top of the live one, leaving the first holding
        // the microphone for the life of the process and leaving its row `isComplete = 0` until a
        // later cleanup reached it (#195), and overwrote `rotationJob` and `flushJob` without
        // cancelling them, leaving two rotation loops racing for the rest of the session (#61).
        if (recordingStarted) {
            Log.i(TAG, "Already recording; ignoring a duplicate start")
            return START_STICKY
        }
        recordingStarted = true

        // Accept flush requests from the moment the UI can see the service as running —
        // the collector only comes up inside startRecordingLoop() below (issue #47).
        flushCoordinator.reopen()
        _isRunning.value = true
        retentionScheduler.onRecordingStarted()

        serviceScope.launch {
            try {
                markSessionStarted()
                startRecordingLoop()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The collector lives at the end of startRecordingLoop(), so a failure
                // before it means nothing will ever serve a queued request (issue #47).
                Log.e(TAG, "Recording loop failed to start", e)
                flushCoordinator.abandonAll(FlushAbandonedException())
                stopBecauseRecordingFailed(e)
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        destroyed = true
        _isRunning.value = false
        // Leave the foreground explicitly rather than letting the service record be torn down
        // underneath it. A service that stops moments after `startForeground` — which is exactly
        // what a recorder that refuses to open now causes — otherwise risks the framework's
        // "startForegroundService() did not then call startForeground()" crash, and this also
        // takes the recording notification down at once instead of on teardown's schedule.
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // Fail every queued or in-flight flush before the jobs that would have served
        // them go away, so no caller is left suspended forever (issue #47).
        flushCoordinator.abandonAll(FlushAbandonedException())

        rotationJob?.cancel()
        flushJob?.cancel()
        amplitudeJob?.cancel()

        // Stopping used to race a rotation already past its own stop: it would go on to run
        // `startNewSegment()`, be cancelled at the next suspension point, and leave a started
        // recorder with no owner — the microphone held for the life of the process (#48).
        //
        // Cancelling is only a request, and *waiting* for it here is not an option: this is the
        // main thread, a cancelled rotation cannot abandon a native muxer call part-way, and a
        // blocking join measured in seconds is what the framework's foreground-service timeout
        // and the ANR watchdog both count against. So the two sides shake hands instead. Both
        // `destroyed` is `@Volatile` and `audioRecorder` is an `AtomicReference` that each side
        // *claims* rather than clears, and each side writes its own before reading the other's:
        // this side sets `destroyed` above and claims `audioRecorder` here,
        // while `startNewSegment` publishes the recorder and then re-reads `destroyed`. At least
        // one of the two must observe the other, so a recorder started during teardown is always
        // stopped by somebody — and since `AudioRecorder.stop()` is idempotent, both doing it is
        // harmless.
        stopCurrentRecording()
        // The segment that was open has to be closed by somebody. No stop path used to do it, so
        // its row stayed `isComplete = 0` with `endTime` and `durationMs` zero: a row the prune
        // skips (it only deletes complete rows) and that `getSegmentsInRange` matches on every
        // later save until `cleanUpSegments` reaches it (#62, #195). This is launched, never
        // awaited — see `closeOpenSegment`.
        closeOpenSegment()
        serviceScope.cancel()
        releaseWakeLock()
    }

    private suspend fun startRecordingLoop() {
        // Under the rotation lock, as every other write of `currentSegment` is. The segment the
        // first start opens is the one a stop seconds later has to close, and that close runs on
        // another thread (#62): publishing it outside the lock leaves it unsynchronized with the
        // read that matters most.
        rotationMutex.withLock {
            cleanUpSegmentsBeforeFirstSegment()
            startNewSegment()
        }
        startAmplitudeCapture()

        rotationJob = serviceScope.launch {
            // Once per session: a failure that recurs every minute would otherwise be 60 reports
            // an hour for one defect.
            var rotationFailureReported = false
            while (isActive) {
                delay(SegmentManager.SEGMENT_DURATION_MS)
                try {
                    rotateSegment()
                } catch (e: SegmentStartException) {
                    // The service can no longer record. Carrying on would produce an empty file
                    // and a row every minute behind a notification that says it is recording.
                    Log.e(TAG, "Cannot open a new segment; stopping the service", e)
                    stopBecauseRecordingFailed(e)
                    return@launch
                } catch (e: CancellationException) {
                    // Must be rethrown, never swallowed by the catch below: it extends
                    // IllegalStateException, so a bare `catch (e: Exception)` would turn teardown
                    // into "rotation failed" and keep looping in a cancelled scope (#47).
                    throw e
                } catch (e: Exception) {
                    // One IO or database error used to cancel `rotationJob` outright, silently:
                    // the service kept recording into a single segment that was never finalized
                    // while `amplitudeBuffer` grew for hours (#48). Log and take the next tick.
                    Log.e(TAG, "Segment rotation failed; continuing with the next one", e)
                    if (!rotationFailureReported) {
                        rotationFailureReported = true
                        crashReporter.recordNonFatal(e, "segment_rotation_failed")
                    }
                }
            }
        }

        flushJob = serviceScope.launch {
            flushCoordinator.serveRequests {
                try {
                    rotateSegment()
                } catch (e: SegmentStartException) {
                    // The old segment was finalized, so the caller's save can still use it — but
                    // the replacement never opened, so stop rather than pretend to record (#48).
                    Log.e(TAG, "Flush could not reopen a segment; stopping the service", e)
                    // Launched rather than awaited: the caller's flush must fail now, not after
                    // the settle delay below, and `SaveRecordingUseCase` bounds its own wait.
                    serviceScope.launch { stopBecauseRecordingFailed(e) }
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Flush rotation failed", e)
                    throw e
                }
            }
        }
    }

    /**
     * Repairs or discards the rows earlier sessions left open (#195) before this one opens its
     * own, so no row this session creates can be mistaken for one. A failure is logged and the
     * recording goes ahead: the next rotation tries again, and refusing to record over leftover
     * rows would cost the user the audio they started this for.
     */
    private suspend fun cleanUpSegmentsBeforeFirstSegment() {
        try {
            segmentManager.cleanUpSegments(liveSegmentId = null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Could not clean up leftover segments before recording", e)
            crashReporter.recordNonFatal(e, "segment_cleanup_failed")
        }
    }

    /**
     * Opens the next segment. Throws [SegmentStartException] if the recorder will not start.
     *
     * The failure is surfaced rather than logged and swallowed (#48). Swallowing left
     * `audioRecorder` null while `currentSegment` stayed set, so every following minute wrote an
     * empty file and another database row while the user watched a notification that said the app
     * was recording.
     */
    private suspend fun startNewSegment() {
        // Teardown has begun; opening a segment now would leave one nothing is going to close.
        if (destroyed) return

        var reservedId: String? = null
        try {
            val newSegment = segmentManager.prepareSegment(System.currentTimeMillis())
            val segment = segmentManager.createSegmentEntry(newSegment)
            reservedId = segment.id

            // Published only once the row exists. Assigning the waveform path first left the
            // service pointing at a new segment's file while `currentSegment` still named the old
            // one if the insert failed, and the next rotation wrote one segment's amplitudes into
            // the other's file.
            currentSegment = segment
            currentWaveformFile = newSegment.waveformFile
            withAmplitudeBuffer { buffer ->
                buffer.clear()
                liveSegmentId = segment.id
                liveWaveform.publish(segment.id, buffer)
            }

            val recorder = audioRecorderFactory.create()
            recorder.start(newSegment.audioFile)
            audioRecorder.set(recorder)

            // The other half of the teardown handshake described in `onDestroy`: publish the
            // recorder first, then re-read `destroyed`. If teardown began while this segment was
            // opening, close it here rather than leave it for an `onDestroy` that has already
            // looked. It is closed the way an ordinary stop now closes a segment (#62) — not
            // merely stopped — or a segment opened during teardown would be precisely the orphan
            // row that stop path was changed to stop producing.
            if (destroyed) closeOpenSegment()
        } catch (e: CancellationException) {
            // Teardown, not a failure to record. Wrapping it would make the rotation loop stop the
            // service for "cannot open a segment" when the service is already going away.
            throw e
        } catch (e: Exception) {
            // Leave nothing half-open behind: the row and the empty file this reserved would
            // otherwise never be reclaimed, and an incomplete row matches every later range query.
            currentSegment = null
            currentWaveformFile = null
            reservedId?.let { id ->
                try {
                    segmentManager.discardSegment(id)
                } catch (discardFailure: CancellationException) {
                    throw discardFailure
                } catch (discardFailure: Exception) {
                    Log.e(TAG, "Failed to discard the segment that could not be started", discardFailure)
                }
            }
            throw SegmentStartException(e)
        }
    }

    /**
     * Runs [block] with exclusive access to [amplitudeBuffer].
     *
     * [rotateSegment] joins the amplitude coroutine before reading the buffer, but `onDestroy`
     * cannot join anything — it runs on the main thread — so its bare `cancel()` can leave the
     * coroutine mid-append while a surviving rotation reads. A plain `ArrayList` mutated from two
     * threads is the exact defect #48 item 6 names; a lock closes it on *every* path rather than
     * only the one that can afford to wait.
     */
    private inline fun <T> withAmplitudeBuffer(block: (MutableList<Float>) -> T): T =
        synchronized(amplitudeBufferLock) { block(amplitudeBuffer) }

    private fun startAmplitudeCapture() {
        amplitudeJob?.cancel()
        amplitudeJob = serviceScope.launch {
            while (isActive) {
                delay(WaveformRepository.SAMPLE_INTERVAL_MS)
                val amplitude = try {
                    audioRecorder.get()?.maxAmplitude()?.let {
                        // Normalize to 0.0-1.0 range (max amplitude is ~32767 for 16-bit)
                        (it / 32767f).coerceIn(0f, 1f)
                    } ?: 0f
                } catch (e: Exception) {
                    0f
                }
                // Capped as a last resort: the buffer is normally drained and cleared by every
                // rotation, but before the rotation loop caught its own errors a stuck rotation
                // let it grow for hours (#48).
                withAmplitudeBuffer { buffer ->
                    if (buffer.size < MAX_AMPLITUDE_SAMPLES) buffer.add(amplitude)
                    liveSegmentId?.let { liveWaveform.publish(it, buffer) }
                }
            }
        }
    }

    private suspend fun rotateSegment() = rotationMutex.withLock {
        val segmentToFinalize = currentSegment ?: return@withLock

        // Stop amplitude capture and *wait* for it. Cancellation alone is only a request: the
        // coroutine could still be between its delay and its `add`, so the `toList()` below raced
        // a plain `ArrayList` being mutated, and `startNewSegment`'s `clear()` raced it too (#48).
        amplitudeJob?.cancelAndJoin()
        amplitudeJob = null

        // Stop current recording
        stopCurrentRecording()

        // The housekeeping for the segment just closed. It runs in its own try because the next
        // segment must open whatever happens here: the recorder is already stopped at this point,
        // so letting a failed waveform write or a locked database skip the reopen would leave the
        // service alive and recording *nothing* until the next tick a minute later — behind a
        // notification saying it is recording. With the rotation loop now surviving errors, a
        // persistent failure (a full disk) would do that for hours (#48).
        val housekeepingFailure = try {
            // Nulled here too: if teardown makes the reopen below return early, the capture
            // restarted after it would otherwise publish an empty buffer over this segment.
            val amplitudes = withAmplitudeBuffer { buffer ->
                liveSegmentId = null
                buffer.toList().also { buffer.clear() }
            }
            currentWaveformFile?.let { file ->
                waveformRepository.saveAmplitudes(file, amplitudes)
            }
            segmentManager.finalizeSegment(segmentToFinalize.id, System.currentTimeMillis())
            // No live row to protect: the closed one is complete and the next is not inserted
            // until startNewSegment() below, all under rotationMutex. This also does the prune.
            segmentManager.cleanUpSegments(liveSegmentId = null)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }

        // Always reopen, on every path out of the housekeeping above. If the reopen itself fails
        // its exception wins — the service is stopping either way — but the housekeeping failure
        // rides along, or the real cause (a full disk, a locked database) would vanish.
        try {
            startNewSegment()
            startAmplitudeCapture()
        } catch (e: Throwable) {
            housekeepingFailure?.let(e::addSuppressed)
            throw e
        }

        // Only now report the failure. Held back so the reopen above cannot be skipped, but not
        // swallowed: a flush that could not finalize its segment must fail its caller rather than
        // let `SaveRecordingUseCase` proceed as though the segment were complete.
        housekeepingFailure?.let { throw it }
    }

    /**
     * Stops the service because it cannot record, rather than leaving it in the foreground behind
     * a notification that says it is (#48).
     *
     * `_isRunning` drops immediately so the UI stops claiming to record; the actual stop waits out
     * [FOREGROUND_SETTLE_MS] so the framework does not kill the process for leaving the foreground
     * too soon after entering it.
     */
    private suspend fun stopBecauseRecordingFailed(cause: Throwable) {
        crashReporter.recordNonFatal(cause, "recording_stopped_on_failure")
        val startId = latestStartId
        _isRunning.value = false
        // Reopen the door for a start arriving during the settle below (#61). The jobs this one
        // leaves behind are already finishing — the rotation loop returns right after this call
        // and the flush collector throws out of `serveRequests` — so a start that gets in here
        // replaces them rather than racing them.
        recordingStarted = false

        // Fail any save waiting on a flush now, rather than leaving it to time out against a
        // service that has already decided it cannot record (#47's handshake, #48's stop path).
        // Guarded on still owning the start: the coordinator is process-global, so abandoning it
        // after a fresh `onStartCommand` has called `reopen()` would leave that live session
        // refusing every flush until the next start.
        if (latestStartId == startId) {
            flushCoordinator.abandonAll(FlushAbandonedException())
        }

        // Tell the user. A service that goes away silently leaves someone who started a background
        // recording hours ago to discover the gap when their save comes back empty, and #48's
        // defect 4 asks for the failure to be surfaced, not just acted on.
        notifyRecordingStopped()

        // Crash recovery must not restart a session that just failed; it would fail the same way.
        clearCrashRecoveryFlag()

        delay(FOREGROUND_SETTLE_MS)
        // Bound to this start, so a recording the user began during the settle above survives.
        stopSelf(startId)
    }

    /**
     * Hands the open segment to [applicationScope] to be closed, and returns at once.
     *
     * Called from `onDestroy` (the main thread, which must never block) and from [startNewSegment]
     * when it finds teardown has begun. Both are safe to call repeatedly and from either side at
     * once: [closeCurrentSegment] claims the segment under [rotationMutex], so whichever call
     * arrives second finds nothing to do.
     */
    private fun closeOpenSegment() {
        applicationScope.launch {
            try {
                closeCurrentSegment()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Nothing above this can report it — the service is gone — and an uncaught throw
                // on a launched coroutine takes the process down.
                Log.e(TAG, "Could not close the segment that was open when the service stopped", e)
            }
            // After the close, so the segment just finalized counts: nothing prunes a stopped
            // buffer until the job this schedules (#239).
            try {
                retentionScheduler.reschedule()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Could not schedule the stopped buffer's retention", e)
            }
        }
    }

    /**
     * Closes the segment that was open when the service stopped: finalized if it captured audio,
     * discarded if it did not.
     *
     * **Why either and not always finalize.** A finalized row is a claim that there is audio to
     * read at `filePath`. A segment whose recorder never wrote anything — opened and stopped in
     * the same breath during teardown — would make that claim falsely, and `getSegmentsInRange`
     * would hand it to every save in the buffer window for `MediaExtractor` to choke on. An
     * emptiness test is the honest one here, and it is the file that is checked rather than the
     * clock: a segment the user stopped a quarter of a second after it opened is real audio they
     * asked for, while a minute-old segment with a zero-byte file is not.
     *
     * Takes [rotationMutex], so it cannot interleave with a rotation that is part-way through
     * finalizing one segment and opening the next, and so a segment is closed exactly once.
     */
    private suspend fun closeCurrentSegment() = rotationMutex.withLock {
        // Idempotent and atomic, so this is also the path that stops a recorder teardown raced.
        stopCurrentRecording()

        val segment = currentSegment ?: return@withLock
        val waveformFile = currentWaveformFile
        currentSegment = null
        currentWaveformFile = null

        val amplitudes = withAmplitudeBuffer { buffer ->
            liveSegmentId = null
            buffer.toList().also { buffer.clear() }
        }

        if (File(segment.filePath).length() == 0L) {
            // Nothing was captured. Finalizing would leave a row nothing can read; leaving it
            // incomplete is the orphan #62 is about. Take the row and both files away instead.
            segmentManager.discardSegment(segment.id)
            return@withLock
        }

        waveformFile?.let { waveformRepository.saveAmplitudes(it, amplitudes) }
        segmentManager.finalizeSegment(segment.id, System.currentTimeMillis())
    }

    /**
     * Clears the flag `BootReceiver` restarts a recording from, for a stop the user or the service
     * itself decided on.
     *
     * Always awaited by its caller *before* the `stopSelf` that follows it: `onDestroy` cancels
     * `serviceScope`, so a write merely launched alongside the stop can be thrown away before it
     * commits (#63). A failure is logged rather than thrown — the stop must happen either way.
     */
    private suspend fun clearCrashRecoveryFlag() {
        runCatching { appPreferences.setWasRecordingBeforeShutdown(false) }
            .exceptionOrNull()
            ?.let { Log.e(TAG, "Failed to clear the crash-recovery flag", it) }
    }

    /**
     * A session is an unexpected stop until a stop path says otherwise, so a kill that reaches no
     * stop path is still recognised as one (#239). Never fatal: the recording matters more.
     */
    private suspend fun markSessionStarted() {
        runCatching { appPreferences.markRecordingStarted() }
            .exceptionOrNull()
            ?.let { Log.e(TAG, "Failed to record the session start", it) }
    }

    private suspend fun recordUserStop() {
        runCatching { appPreferences.setRecordingStopReason(RecordingStopReason.USER) }
            .exceptionOrNull()
            ?.let { Log.e(TAG, "Failed to record the stop reason", it) }
    }

    private fun notifyRecordingStopped() {
        val notifications = NotificationManagerCompat.from(this)
        if (!notifications.areNotificationsEnabled()) {
            // Not a crash, but not delivered either: say so, or the only record of a recording
            // that stopped itself is that it stopped.
            Log.w(TAG, "Recording stopped but notifications are disabled; the user was not told")
            return
        }

        val notification = NotificationCompat.Builder(this, BackRecorderApp.RECOVERY_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_recording_failed_title))
            .setContentText(getString(R.string.notification_recording_failed_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(mainActivityPendingIntent(this, requestCode = 2))
            .setAutoCancel(true)
            .build()
        runCatching {
            notifications.notify(FAILURE_NOTIFICATION_ID, notification)
        }.exceptionOrNull()?.let { Log.e(TAG, "Could not post the recording-failed notification", it) }
    }

    /**
     * Claims the current recorder and stops it, or returns if someone else already claimed it.
     *
     * The claim has to be atomic. A read-then-clear let `onDestroy`'s write of null land between
     * [startNewSegment]'s publish and its own `destroyed` check, wiping the reference without
     * stopping the recorder — the orphaned microphone the teardown handshake exists to prevent.
     * Claiming also means exactly one side ever calls `stop()` on a given recorder, so the main
     * thread never waits on a rotation that is already inside one.
     */
    private fun stopCurrentRecording() {
        val recorder = audioRecorder.getAndSet(null) ?: return
        try {
            recorder.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping recorder", e)
        }
    }

    private fun createNotification(): Notification {
        val openIntent = mainActivityPendingIntent(this)

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RecordingService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, BackRecorderApp.RECORDING_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_recording_title))
            .setContentText(getString(R.string.notification_recording_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.stop_recording), stopIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun acquireWakeLock() {
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "BackRecorder::RecordingWakeLock"
        ).apply {
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
    }
}

package com.backrecorderapp.retention

import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.segment.SegmentManager
import com.backrecorderapp.service.RecordingService
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/** Runs [RetentionWorker] at a moment. A seam: WorkManager does not run on the JVM. */
interface RetentionWork {
    /** Replaces whatever run was scheduled before. */
    fun scheduleAt(time: Long)
    fun cancel()
}

/**
 * Keeps the 72h rule true while nothing is recording (#239). Rotation prunes during a recording,
 * but a stopped buffer would otherwise keep audio until the next start, however long that is. So
 * one job is kept scheduled for the next moment the buffer changes — the oldest segment expiring,
 * or the warning before the newest one does — and every run schedules the one after it.
 */
@Singleton
class RetentionScheduler @Inject constructor(
    private val segmentManager: SegmentManager,
    private val appPreferences: AppPreferences,
    private val work: RetentionWork,
    private val notifier: ExpiryWarningNotifier
) {

    /** The stopped buffer's schedule is moot once recording takes over; see [RetentionPlan]. */
    fun onRecordingStarted(now: Long = System.currentTimeMillis()) {
        work.scheduleAt(now + RetentionPlan.RECORDING_CHECK_INTERVAL_MS)
    }

    suspend fun reschedule(
        now: Long = System.currentTimeMillis(),
        isRecording: () -> Boolean = { RecordingService.isRunning.value }
    ) {
        if (isRecording()) {
            onRecordingStarted(now)
            return
        }
        val next = RetentionPlan.nextRunAt(
            segmentManager.getCompleteSegments(),
            appPreferences.recordingStopReason.first(),
            appPreferences.expiryWarningPosted.first()
        )
        if (next == null) work.cancel() else work.scheduleAt(next)
    }

    /**
     * The job's body: prune, warn if it is time, schedule the next run. Scheduling comes last,
     * because WorkManager cancels a running job when its own unique work is replaced.
     */
    suspend fun runDue(
        now: Long = System.currentTimeMillis(),
        isRecording: () -> Boolean = { RecordingService.isRunning.value }
    ) {
        if (isRecording()) {
            onRecordingStarted(now)
            return
        }
        segmentManager.cleanUpSegments(liveSegmentId = null) { !isRecording() }

        val complete = segmentManager.getCompleteSegments()
        val warnAt = RetentionPlan.warnAt(
            complete,
            appPreferences.recordingStopReason.first(),
            appPreferences.expiryWarningPosted.first()
        )
        val newest = complete.maxByOrNull { it.endTime }
        if (warnAt != null && warnAt <= now && newest != null && !isRecording()) {
            notifier.notifyAudioExpiring(
                stoppedAt = newest.endTime,
                deletionAt = RetentionPlan.expiryOf(newest)
            )
            appPreferences.setExpiryWarningPosted()
        }
        reschedule(now, isRecording)
    }
}

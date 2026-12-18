package com.backrecorderapp.retention

import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.RecordingStopReason
import com.backrecorderapp.data.segment.SegmentManager

/** Audio that the 72h rule deletes within [RetentionPlan.EXPIRY_WARNING_LEAD_MS]. */
data class ExpiringAudio(val start: Long, val end: Long, val firstDeletionAt: Long)

/** When retention acts on a buffer that nothing is recording into (#239). Pure, so it is testable. */
object RetentionPlan {

    const val EXPIRY_WARNING_LEAD_MS = 12 * 60 * 60 * 1000L

    /**
     * How often the job looks again while recording. Rotation prunes then, so the job has nothing
     * to do, but a process the system kills never reaches a stop path to schedule the next
     * deletion, and nothing else would run before the user next opens the app.
     */
    const val RECORDING_CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

    fun expiryOf(segment: SegmentEntity): Long = segment.endTime + SegmentManager.MAX_SEGMENT_AGE_MS

    /** While stopped only the age rule can delete anything, and the oldest segment goes first. */
    fun nextPruneAt(complete: List<SegmentEntity>): Long? = complete.minOfOrNull(::expiryOf)

    /**
     * When to warn that everything is about to go: 12h before the newest audio expires, and only
     * once, and only after a stop the user did not choose — a reminder days after their own Stop
     * would be nagging.
     */
    fun warnAt(
        complete: List<SegmentEntity>,
        stopReason: RecordingStopReason?,
        warningPosted: Boolean
    ): Long? {
        if (stopReason != RecordingStopReason.UNEXPECTED || warningPosted) return null
        return complete.maxOfOrNull(::expiryOf)?.minus(EXPIRY_WARNING_LEAD_MS)
    }

    fun nextRunAt(
        complete: List<SegmentEntity>,
        stopReason: RecordingStopReason?,
        warningPosted: Boolean
    ): Long? = listOfNotNull(nextPruneAt(complete), warnAt(complete, stopReason, warningPosted)).minOrNull()

    /** The audio the age rule deletes in the next 12 hours, or null when there is none. */
    fun expiringAudio(complete: List<SegmentEntity>, now: Long): ExpiringAudio? {
        val expiring = complete.filter { expiryOf(it) <= now + EXPIRY_WARNING_LEAD_MS }
        if (expiring.isEmpty()) return null
        return ExpiringAudio(
            start = expiring.minOf { it.startTime },
            end = expiring.maxOf { it.endTime },
            firstDeletionAt = expiring.minOf(::expiryOf)
        )
    }
}

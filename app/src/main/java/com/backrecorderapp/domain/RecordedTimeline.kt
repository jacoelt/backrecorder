package com.backrecorderapp.domain

import com.backrecorderapp.data.db.SegmentEntity

/** A stretch of uninterrupted recording, in wall-clock time. */
data class RecordedSpan(val start: Long, val end: Long) {
    val duration: Long get() = end - start
}

/** The time between two [RecordedSpan]s, where nothing was recorded. */
data class RecordingGap(val start: Long, val end: Long) {
    val duration: Long get() = end - start
}

/**
 * The buffer as the audio it holds (#239): the recorded spans in order, with the time between
 * them collapsed. Every length the user is shown or charged for is measured here in **recorded**
 * time, so the waveform, the handles, the presets, the free-plan gate and the save all agree on
 * what "the last 15 minutes" is when a pause sits inside it.
 *
 * Segments closer together than [GAP_THRESHOLD_MS] belong to one span: a rotation leaves a few
 * milliseconds between one segment's end and the next one's start, and a service the system
 * restarts within the minute has lost less than one segment. Neither is a pause worth a marker,
 * and the hole is drawn and counted as part of the span.
 */
class RecordedTimeline private constructor(val spans: List<RecordedSpan>) {

    enum class Side { BEFORE, AFTER }

    companion object {
        const val GAP_THRESHOLD_MS = 60_000L

        val EMPTY = RecordedTimeline(emptyList())

        /** [openEnd] stands in for the end of a segment that is still being recorded. */
        fun of(segments: List<SegmentEntity>, openEnd: Long): RecordedTimeline =
            fromIntervals(
                segments.map { segment ->
                    val end = if (segment.isComplete && segment.endTime > 0) segment.endTime else openEnd
                    segment.startTime to maxOf(end, segment.startTime)
                }
            )

        fun fromIntervals(intervals: List<Pair<Long, Long>>): RecordedTimeline {
            val merged = mutableListOf<RecordedSpan>()
            for ((start, end) in intervals.sortedBy { it.first }) {
                val last = merged.lastOrNull()
                if (last != null && start - last.end <= GAP_THRESHOLD_MS) {
                    merged[merged.lastIndex] = last.copy(end = maxOf(last.end, end))
                } else {
                    merged += RecordedSpan(start, end)
                }
            }
            return RecordedTimeline(merged)
        }
    }

    val isEmpty: Boolean get() = spans.isEmpty()

    val start: Long get() = spans.firstOrNull()?.start ?: 0L

    val end: Long get() = spans.lastOrNull()?.end ?: 0L

    val recordedMs: Long get() = spans.sumOf { it.duration }

    val gaps: List<RecordingGap>
        get() = spans.zipWithNext { before, after -> RecordingGap(before.end, after.start) }

    fun gapsWithin(start: Long, end: Long): List<RecordingGap> =
        // Strict: a selection resting on a pause's edge holds no audio on its far side.
        gaps.filter { it.start > start && it.end < end }

    /** Recorded audio between two moments, the gaps between them not counted. */
    fun recordedBetween(start: Long, end: Long): Long =
        spans.sumOf { span -> (minOf(span.end, end) - maxOf(span.start, start)).coerceAtLeast(0) }

    /**
     * Where [time] sits on the recorded axis, from 0 at the buffer's start. A moment inside a gap
     * sits where the gap is drawn: on the boundary between the two spans.
     */
    fun offsetOf(time: Long): Long = recordedBetween(start, time)

    /**
     * The moment at [offset] on the recorded axis. At a span boundary there are two answers, the
     * end of the span before the gap and the start of the one after it; [side] picks one.
     */
    fun timeAt(offset: Long, side: Side): Long {
        if (spans.isEmpty()) return 0L
        var remaining = offset.coerceIn(0L, recordedMs)
        for ((index, span) in spans.withIndex()) {
            val isLast = index == spans.lastIndex
            if (remaining < span.duration || isLast) return span.start + remaining.coerceAtMost(span.duration)
            if (remaining == span.duration && side == Side.BEFORE) return span.end
            remaining -= span.duration
        }
        return end
    }

    /**
     * The start of a window holding [recordedMs] of audio and ending at [end], never before the
     * buffer's start and never inside a gap: landing on a boundary picks the span after it.
     */
    fun timeBefore(end: Long, recordedMs: Long): Long =
        timeAt(offsetOf(end) - recordedMs, Side.AFTER)

    /**
     * [time] moved out of any gap it falls in: forward to the next span's start, or back to the
     * previous span's end. The edge [side] moves away from counts as inside: a selection starting
     * where a pause does, or ending where one ends, holds no audio on that side (#264). Times
     * outside the buffer are clamped to it.
     */
    fun clampToRecorded(time: Long, side: Side): Long {
        if (spans.isEmpty()) return time
        if (time <= start) return start
        if (time >= end) return end
        return when (side) {
            Side.AFTER -> gaps.firstOrNull { time >= it.start && time < it.end }?.end
            Side.BEFORE -> gaps.firstOrNull { time > it.start && time <= it.end }?.start
        } ?: time
    }

    override fun equals(other: Any?): Boolean = other is RecordedTimeline && other.spans == spans

    override fun hashCode(): Int = spans.hashCode()

    override fun toString(): String = "RecordedTimeline($spans)"
}

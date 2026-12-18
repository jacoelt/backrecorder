package com.backrecorderapp.ui.components

import com.backrecorderapp.domain.RecordedTimeline

/**
 * The waveform's horizontal axis: recorded audio laid end to end, with every pause collapsed to a
 * marker [gapWidth] wide (#239). Drawing and dragging both go through it, so the time a handle
 * shows is always the audio drawn under it — which a straight line from the first timestamp to the
 * last stops being as soon as there is a gap.
 */
internal class WaveformAxis(
    private val timeline: RecordedTimeline,
    width: Float,
    gapWidth: Float
) {
    private val spans = timeline.spans

    /** Markers never take more than half the width, however many pauses there are. */
    val gapWidth: Float = if (spans.size < 2) 0f else minOf(gapWidth, width / 2f / (spans.size - 1))

    val recordedWidth = (width - (spans.size - 1).coerceAtLeast(0) * this.gapWidth).coerceAtLeast(0f)
    private val recordedMs = timeline.recordedMs

    /** Offset on the recorded axis where each span starts. */
    private val spanOffsets: List<Long> = spans.runningFold(0L) { acc, span -> acc + span.duration }.dropLast(1)

    private fun widthOf(durationMs: Long): Float =
        if (recordedMs <= 0) 0f else durationMs.toFloat() / recordedMs * recordedWidth

    private fun spanLeft(index: Int): Float = index * gapWidth + widthOf(spanOffsets[index])

    /**
     * Where [time] is drawn. A moment inside a pause is drawn at the start of the span after it,
     * the end of a span just before the marker that follows it.
     */
    fun xOf(time: Long): Float {
        if (spans.isEmpty()) return 0f
        val index = spans.indexOfFirst { time <= it.end }.takeIf { it >= 0 } ?: spans.lastIndex
        val span = spans[index]
        val within = (time.coerceIn(span.start, span.end) - span.start)
        return spanLeft(index) + widthOf(within)
    }

    /**
     * The moment drawn at [x]. Over a marker, the start handle takes the span after it and the
     * end handle the span before, so neither comes to rest inside a pause.
     */
    fun timeAt(x: Float, handle: SelectionHandle): Long {
        if (spans.isEmpty()) return 0L
        for ((index, span) in spans.withIndex()) {
            val left = spanLeft(index)
            if (x < left) {
                if (index == 0) return span.start
                return if (handle == SelectionHandle.START) span.start else spans[index - 1].end
            }
            val width = widthOf(span.duration)
            if (x <= left + width) {
                if (width <= 0f) return span.start
                return span.start + ((x - left) / width * span.duration).toLong()
            }
        }
        return timeline.end
    }

    /** The left edge of each marker, in order: one per pause. */
    fun gapLefts(): List<Float> = (1 until spans.size).map { spanLeft(it) - gapWidth }

    /** Where the bar for a point [fraction] of the way through the recorded audio goes. */
    fun xOfRecordedFraction(fraction: Float): Float {
        if (spans.isEmpty()) return 0f
        val offset = (fraction * recordedMs).toLong()
        val index = spanOffsets.indexOfLast { it <= offset }.coerceAtLeast(0)
        return spanLeft(index) + widthOf(offset - spanOffsets[index])
    }
}

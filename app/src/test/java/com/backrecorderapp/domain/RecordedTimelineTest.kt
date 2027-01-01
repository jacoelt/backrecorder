package com.backrecorderapp.domain

import com.backrecorderapp.domain.RecordedTimeline.Side
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordedTimelineTest {

    private val minute = 60_000L
    private val hour = 60 * minute

    /** 10:00–10:30, a three-hour pause, then 13:30–13:45. */
    private val t0 = 10 * hour
    private val timeline = RecordedTimeline.fromIntervals(
        listOf(
            t0 to t0 + 15 * minute,
            t0 + 15 * minute + 20 to t0 + 30 * minute, // a rotation's few ms: not a pause
            t0 + 3 * hour + 30 * minute to t0 + 3 * hour + 45 * minute
        )
    )
    private val gapStart = t0 + 30 * minute
    private val gapEnd = t0 + 3 * hour + 30 * minute

    @Test
    fun `an open segment runs to the moment given for it`() {
        fun row(id: String, start: Long, end: Long, complete: Boolean) = com.backrecorderapp.data.db.SegmentEntity(
            id = id, filePath = "/$id", waveformPath = "/$id.bin",
            startTime = start, endTime = end, durationMs = if (complete) end - start else 0L, isComplete = complete
        )
        val openEnd = t0 + 3 * minute
        val built = RecordedTimeline.of(
            listOf(row("done", t0, t0 + minute, true), row("open", t0 + minute, 0L, false)),
            openEnd
        )

        assertEquals(openEnd, built.end)
        assertEquals(3 * minute, built.recordedBetween(t0, openEnd))
    }

    @Test
    fun `segments a rotation apart form one span and a pause separates two`() {
        assertEquals(2, timeline.spans.size)
        assertEquals(listOf(RecordingGap(gapStart, gapEnd)), timeline.gaps)
        assertEquals(45 * minute, timeline.recordedMs)
    }

    @Test
    fun `a moment inside a gap sits on the boundary of the recorded axis`() {
        assertEquals(30 * minute, timeline.offsetOf(gapStart))
        assertEquals(30 * minute, timeline.offsetOf(gapStart + hour))
        assertEquals(30 * minute, timeline.offsetOf(gapEnd))
        assertEquals(35 * minute, timeline.offsetOf(gapEnd + 5 * minute))
    }

    @Test
    fun `the boundary has two moments and the side picks one`() {
        assertEquals(gapStart, timeline.timeAt(30 * minute, Side.BEFORE))
        assertEquals(gapEnd, timeline.timeAt(30 * minute, Side.AFTER))
        assertEquals(t0 + 10 * minute, timeline.timeAt(10 * minute, Side.AFTER))
        assertEquals(gapEnd + 5 * minute, timeline.timeAt(35 * minute, Side.BEFORE))
    }

    @Test
    fun `positions and times convert back and forth on both sides of a gap`() {
        listOf(t0, t0 + 7 * minute, gapStart, gapEnd, gapEnd + 9 * minute, timeline.end).forEach { time ->
            val side = if (time == gapStart) Side.BEFORE else Side.AFTER
            assertEquals(time, timeline.timeAt(timeline.offsetOf(time), side))
        }
    }

    @Test
    fun `a window of recorded minutes reaches back across the gap`() {
        val end = timeline.end
        assertEquals(end - 10 * minute, timeline.timeBefore(end, 10 * minute))
        // 15 after the pause, then 5 more before it.
        assertEquals(gapStart - 5 * minute, timeline.timeBefore(end, 20 * minute))
        assertEquals(20 * minute, timeline.recordedBetween(timeline.timeBefore(end, 20 * minute), end))
    }

    @Test
    fun `a window starting exactly at the gap starts after it, never inside it`() {
        assertEquals(gapEnd, timeline.timeBefore(timeline.end, 15 * minute))
    }

    @Test
    fun `a window longer than the buffer starts at its beginning`() {
        assertEquals(t0, timeline.timeBefore(timeline.end, 10 * hour))
    }

    @Test
    fun `clamping moves a moment out of the gap toward the side asked for`() {
        assertEquals(gapEnd, timeline.clampToRecorded(gapStart + hour, Side.AFTER))
        assertEquals(gapStart, timeline.clampToRecorded(gapStart + hour, Side.BEFORE))
        assertEquals(t0 + minute, timeline.clampToRecorded(t0 + minute, Side.AFTER))
        assertEquals(t0, timeline.clampToRecorded(t0 - hour, Side.BEFORE))
    }

    @Test
    fun `clamping moves off the edge of the gap that borders no audio on that side`() {
        assertEquals(gapEnd, timeline.clampToRecorded(gapStart, Side.AFTER))
        assertEquals(gapStart, timeline.clampToRecorded(gapStart, Side.BEFORE))
        assertEquals(gapStart, timeline.clampToRecorded(gapEnd, Side.BEFORE))
        assertEquals(gapEnd, timeline.clampToRecorded(gapEnd, Side.AFTER))
    }

    @Test
    fun `recorded time between two moments leaves the gap out`() {
        assertEquals(10 * minute, timeline.recordedBetween(gapStart - 5 * minute, gapEnd + 5 * minute))
        assertTrue(timeline.gapsWithin(gapStart - minute, gapEnd + minute).isNotEmpty())
        assertTrue(timeline.gapsWithin(gapEnd, timeline.end).isEmpty())
        assertTrue(timeline.gapsWithin(gapStart, timeline.end).isEmpty())
    }
}

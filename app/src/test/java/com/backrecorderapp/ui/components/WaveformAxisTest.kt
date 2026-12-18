package com.backrecorderapp.ui.components

import com.backrecorderapp.domain.RecordedTimeline
import org.junit.Assert.assertEquals
import org.junit.Test

class WaveformAxisTest {

    private val minute = 60_000L
    private val hour = 60 * minute

    /** 30 recorded minutes, a 3h pause, 30 more: on 1000 px with a 40 px marker, 480 px each. */
    private val t0 = 100 * hour
    private val gapStart = t0 + 30 * minute
    private val gapEnd = gapStart + 3 * hour
    private val timeline = RecordedTimeline.fromIntervals(listOf(t0 to gapStart, gapEnd to gapEnd + 30 * minute))
    private val axis = WaveformAxis(timeline, width = 1000f, gapWidth = 40f)

    @Test
    fun `each span takes the width of its audio and the pause only its marker`() {
        assertEquals(0f, axis.xOf(t0), 0.01f)
        assertEquals(240f, axis.xOf(t0 + 15 * minute), 0.01f)
        assertEquals(480f, axis.xOf(gapStart), 0.01f)
        assertEquals(520f, axis.xOf(gapEnd), 0.01f)
        assertEquals(1000f, axis.xOf(gapEnd + 30 * minute), 0.01f)
        assertEquals(listOf(480f), axis.gapLefts())
    }

    @Test
    fun `a moment inside the pause is drawn after the marker`() {
        assertEquals(520f, axis.xOf(gapStart + hour), 0.01f)
    }

    @Test
    fun `positions turn back into the times drawn there`() {
        assertEquals(t0 + 15 * minute, axis.timeAt(240f, SelectionHandle.START))
        assertEquals(gapEnd + 15 * minute, axis.timeAt(760f, SelectionHandle.END))
    }

    @Test
    fun `a handle over the marker takes the edge of the span on its own side`() {
        assertEquals(gapEnd, axis.timeAt(500f, SelectionHandle.START))
        assertEquals(gapStart, axis.timeAt(500f, SelectionHandle.END))
    }

    @Test
    fun `markers never take more than half the width`() {
        val crowded = RecordedTimeline.fromIntervals((0 until 50).map { i -> i * hour to i * hour + minute })
        val axis = WaveformAxis(crowded, width = 1000f, gapWidth = 40f)
        assertEquals(500f / 49, axis.gapWidth, 0.01f)
    }

    @Test
    fun `with no pause the axis is the straight line it always was`() {
        val plain = WaveformAxis(RecordedTimeline.fromIntervals(listOf(0L to hour)), 600f, 40f)
        assertEquals(300f, plain.xOf(30 * minute), 0.01f)
        assertEquals(45 * minute, plain.timeAt(450f, SelectionHandle.START))
        assertEquals(0f, plain.gapWidth, 0f)
    }
}

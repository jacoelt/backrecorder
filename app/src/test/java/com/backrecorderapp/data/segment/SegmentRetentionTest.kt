package com.backrecorderapp.data.segment

import com.backrecorderapp.data.db.SegmentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The two retention rules of #239: the newest 24h of recorded audio, and nothing older than 72h. */
class SegmentRetentionTest {

    private val minute = 60_000L
    private val hour = 60 * minute
    private val now = 1_000 * hour

    private fun segment(id: String, end: Long, durationMs: Long = minute) = SegmentEntity(
        id = id,
        filePath = "/$id.m4a",
        waveformPath = "/$id.bin",
        startTime = end - durationMs,
        endTime = end,
        durationMs = durationMs,
        isComplete = true
    )

    /** [count] one-minute segments ending at [end], newest last. */
    private fun session(prefix: String, count: Int, end: Long) =
        (0 until count).map { segment("$prefix$it", end - (count - 1 - it) * minute) }

    @Test
    fun `exactly 24 hours of recorded audio is kept whole`() {
        val buffer = session("s", 1440, now)
        assertTrue(segmentsToPrune(buffer, now).isEmpty())
    }

    @Test
    fun `one minute past 24 hours of audio drops the oldest minute`() {
        val buffer = session("s", 1441, now)
        assertEquals(listOf("s0"), segmentsToPrune(buffer, now).map { it.id })
    }

    @Test
    fun `audio before a long pause is kept, because the pause holds no audio`() {
        val before = session("before", 60, now - 30 * hour)
        val after = session("after", 60, now)
        assertTrue(segmentsToPrune(before + after, now).isEmpty())
    }

    @Test
    fun `the 24 hours are counted across the pause, newest first`() {
        val before = session("before", 600, now - 40 * hour)
        val after = session("after", 900, now)
        val pruned = segmentsToPrune(before + after, now).map { it.id }
        // 900 newest minutes after the pause, then the newest 540 before it.
        assertEquals((0 until 60).map { "before$it" }.toSet(), pruned.toSet())
    }

    @Test
    fun `nothing that ended more than 72 hours ago is kept, whatever the minute budget allows`() {
        val old = session("old", 10, now - 72 * hour - minute)
        val recent = session("recent", 10, now)
        assertEquals(old.map { it.id }.toSet(), segmentsToPrune(old + recent, now).map { it.id }.toSet())
    }

    @Test
    fun `a full 24 hours all older than 72 hours is deleted entirely`() {
        val buffer = session("s", 1440, now - 73 * hour)
        assertEquals(1440, segmentsToPrune(buffer, now).size)
    }

    @Test
    fun `age is measured from the segment's end, not its start`() {
        val straddling = segment("edge", end = now - 72 * hour + 1, durationMs = minute)
        assertTrue(segmentsToPrune(listOf(straddling), now).isEmpty())
    }
}

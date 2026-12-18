package com.backrecorderapp.domain

import com.backrecorderapp.data.db.SegmentEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class GapMarkerPartsTest {

    private fun segment(id: String, start: Long, end: Long) = SegmentEntity(
        id = id, filePath = "/$id", waveformPath = "/$id.bin",
        startTime = start, endTime = end, durationMs = end - start, isComplete = true
    )

    @Test
    fun `a save across a pause gets one marker at the join`() {
        val parts = partsWithGapMarkers(
            listOf(
                segment("a", 0, 60_000),
                segment("b", 60_005, 120_000),
                segment("c", 3_600_000, 3_660_000)
            )
        )
        assertEquals(
            listOf(SavePart.Segment(0), SavePart.Segment(1), SavePart.GapMarker, SavePart.Segment(2)),
            parts
        )
    }

    @Test
    fun `a save with no pause has no marker`() {
        val parts = partsWithGapMarkers(listOf(segment("a", 0, 60_000), segment("b", 60_010, 120_000)))
        assertEquals(listOf(SavePart.Segment(0), SavePart.Segment(1)), parts)
    }
}

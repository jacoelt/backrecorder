package com.backrecorderapp.data.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Drive staging follows the device's two retention rules (#239). */
class StagingRetentionTest {

    private val minute = 60_000L
    private val hour = 60 * minute
    private val now = 1_000 * hour

    @Test
    fun `files uploaded in the last 72 hours stay while within 24 hours of audio`() {
        val files = listOf(DriveFileInfo("recent", now - 2 * hour), DriveFileInfo("days", now - 60 * hour))
        assertTrue(stagingFilesToPrune(files, now).isEmpty())
    }

    @Test
    fun `files older than 72 hours go`() {
        val files = listOf(DriveFileInfo("old", now - 73 * hour), DriveFileInfo("recent", now - hour))
        assertEquals(listOf("old"), stagingFilesToPrune(files, now).map { it.id })
    }

    @Test
    fun `only the newest 24 hours of segments are kept`() {
        val files = (0 until 1441).map { DriveFileInfo("f$it", now - it * minute) }
        assertEquals(listOf("f1440"), stagingFilesToPrune(files, now).map { it.id })
    }
}

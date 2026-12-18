package com.backrecorderapp.data.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Drive staging follows the 72h age rule (#239); the folder is shared by every install, so no file count. */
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
    fun `age is measured from the recording, not the upload`() {
        val recorded = now - 73 * hour
        val name = "segment_" + java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
            .withZone(java.time.ZoneId.systemDefault())
            .format(java.time.Instant.ofEpochMilli(recorded)) + "_id.m4a"
        val uploadedLate = DriveFileInfo(
            "late",
            createdTime = now - hour,
            recordedTime = minOf(recordedTimeFromName(name) ?: now - hour, now - hour)
        )

        assertEquals(recorded, recordedTimeFromName(name))
        assertEquals(listOf("late"), stagingFilesToPrune(listOf(uploadedLate), now).map { it.id })
    }

    @Test
    fun `a name that is not a segment's falls back to the upload time`() {
        assertEquals(null, recordedTimeFromName("notes.txt"))
        assertEquals(null, recordedTimeFromName(null))
    }

    @Test
    fun `more than 24 hours of recent audio is kept, since other phones may share the folder`() {
        val files = (0 until 1441).map { DriveFileInfo("f$it", now - it * minute) }
        assertTrue(stagingFilesToPrune(files, now).isEmpty())
    }
}

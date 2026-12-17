package com.backrecorderapp.data.segment

import android.content.Context
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.db.SegmentEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File

class SegmentManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var segmentDao: SegmentDao
    private lateinit var segmentManager: SegmentManager
    private val probedDurations = mutableMapOf<String, Long>()

    @Before
    fun setup() {
        context = mockk(relaxed = true)
        segmentDao = mockk(relaxed = true)

        every { context.cacheDir } returns tempFolder.root
        coEvery { segmentDao.getIncompleteSegments() } returns emptyList()
        coEvery { segmentDao.getSegmentsOlderThan(any()) } returns emptyList()

        segmentManager = SegmentManager(context, segmentDao) { file -> probedDurations[file.name] }
    }

    /**
     * Pins the whole name, not just the id: the readable timestamp prefix is what keeps the cache
     * directory browsable, and the swap from `SimpleDateFormat` to `DateTimeFormatter` would
     * otherwise be unguarded.
     */
    @Test
    fun `prepareSegment names both files from the segment id`() {
        val prepared = segmentManager.prepareSegment(1712678400000L)

        assertTrue(
            "Unexpected segment filename: ${prepared.audioFile.name}",
            prepared.audioFile.name.matches(Regex("""segment_\d{8}_\d{6}_${prepared.id}\.m4a"""))
        )
        assertTrue(
            "Unexpected waveform filename: ${prepared.waveformFile.name}",
            prepared.waveformFile.name.matches(Regex("""waveform_\d{8}_\d{6}_${prepared.id}\.bin"""))
        )
    }

    /**
     * Regression guard for #46: a flush rotates a segment on demand, so a replacement can open in
     * the very millisecond its predecessor started. Second-resolution names gave both the same
     * path, and the replacement's muxer truncated the audio just finalized.
     */
    @Test
    fun `two segments prepared in the same millisecond get distinct paths`() {
        val startTime = 1712678400000L

        val first = segmentManager.prepareSegment(startTime)
        val second = segmentManager.prepareSegment(startTime)

        assertNotEquals("Segment ids must be unique", first.id, second.id)
        assertNotEquals(
            "Same-millisecond segments share an audio path",
            first.audioFile.absolutePath,
            second.audioFile.absolutePath
        )
        assertNotEquals(
            "Same-millisecond segments share a waveform path",
            first.waveformFile.absolutePath,
            second.waveformFile.absolutePath
        )
    }

    /**
     * The row must carry the id and the paths it was prepared with, or a row ends up pointing at
     * a file nothing wrote.
     */
    @Test
    fun `createSegmentEntry inserts the prepared segment`() = runTest {
        val slot = slot<SegmentEntity>()
        coEvery { segmentDao.insert(capture(slot)) } returns Unit
        val prepared = segmentManager.prepareSegment(1000L)

        val segment = segmentManager.createSegmentEntry(prepared)

        assertEquals("The returned entity must be the one inserted", slot.captured, segment)
        assertEquals(prepared.id, slot.captured.id)
        assertEquals(prepared.audioFile.absolutePath, slot.captured.filePath)
        assertEquals(prepared.waveformFile.absolutePath, slot.captured.waveformPath)
        assertEquals(1000L, slot.captured.startTime)
        assertFalse(slot.captured.isComplete)
        assertEquals(0L, slot.captured.endTime)
    }

    @Test
    fun `finalizeSegment marks segment as complete`() = runTest {
        val existingSegment = SegmentEntity(
            id = "test-id",
            filePath = "/test/segment.m4a",
            waveformPath = "/test/waveform.bin",
            startTime = 1000L,
            endTime = 0L,
            durationMs = 0L,
            isComplete = false
        )

        coEvery { segmentDao.getById("test-id") } returns existingSegment

        val updateSlot = slot<SegmentEntity>()
        coEvery { segmentDao.update(capture(updateSlot)) } returns Unit

        segmentManager.finalizeSegment("test-id", 61000L)

        assertTrue(updateSlot.captured.isComplete)
        assertEquals(61000L, updateSlot.captured.endTime)
        assertEquals(60000L, updateSlot.captured.durationMs)
    }

    @Test
    fun `finalizeSegment leaves an already complete row alone`() = runTest {
        coEvery { segmentDao.getById("done") } returns SegmentEntity(
            id = "done", filePath = "", waveformPath = "",
            startTime = 1_000L, endTime = 43_500L, durationMs = 42_500L, isComplete = true
        )

        segmentManager.finalizeSegment("done", 999_000L)

        coVerify(exactly = 0) { segmentDao.update(any()) }
    }

    @Test
    fun `cleanUpSegments prunes complete segments older than 24h`() = runTest {
        val oldSegment = SegmentEntity(
            id = "old-id",
            filePath = tempFolder.newFile("old_segment.m4a").absolutePath,
            waveformPath = tempFolder.newFile("old_waveform.bin").absolutePath,
            startTime = 0L,
            endTime = 60000L,
            durationMs = 60000L,
            isComplete = true
        )

        coEvery { segmentDao.getSegmentsOlderThan(any()) } returns listOf(oldSegment)

        segmentManager.cleanUpSegments(liveSegmentId = null)

        coVerify { segmentDao.delete(oldSegment) }
    }

    /**
     * #195: a row left open by a session whose recorder was stopped holds real audio. Finalizing
     * it from the file's own duration keeps that audio and takes it out of every range query.
     */
    @Test
    fun `an orphan whose file reports a duration is finalized from that duration`() = runTest {
        val orphan = orphanWithFiles("readable", startTime = 5_000L)
        probedDurations["readable.m4a"] = 42_500L
        coEvery { segmentDao.getIncompleteSegments() } returns listOf(orphan)
        val updated = slot<SegmentEntity>()
        coEvery { segmentDao.update(capture(updated)) } returns Unit

        segmentManager.cleanUpSegments(liveSegmentId = null)

        assertTrue(updated.captured.isComplete)
        assertEquals(47_500L, updated.captured.endTime)
        assertEquals(42_500L, updated.captured.durationMs)
        coVerify(exactly = 0) { segmentDao.delete(any()) }
        assertTrue("A repaired segment keeps its audio", File(orphan.filePath).exists())
    }

    /** A file cut short by a process kill has no MOOV atom: nothing can read it, so it goes. */
    @Test
    fun `an orphan whose file cannot be read is discarded with both files`() = runTest {
        val orphan = orphanWithFiles("truncated")
        coEvery { segmentDao.getIncompleteSegments() } returns listOf(orphan)

        segmentManager.cleanUpSegments(liveSegmentId = null)

        coVerify { segmentDao.delete(orphan) }
        coVerify(exactly = 0) { segmentDao.update(any()) }
        assertFalse(File(orphan.filePath).exists())
        assertFalse(File(orphan.waveformPath).exists())
    }

    /** The test is "not the live row", never an age: a recent incomplete row is not live by being recent. */
    @Test
    fun `a recent orphan is cleaned up just like an old one`() = runTest {
        val orphan = orphanWithFiles("recent", startTime = System.currentTimeMillis())
        coEvery { segmentDao.getIncompleteSegments() } returns listOf(orphan)

        segmentManager.cleanUpSegments(liveSegmentId = null)

        coVerify { segmentDao.delete(orphan) }
    }

    @Test
    fun `the live segment is never touched`() = runTest {
        val live = orphanWithFiles("live")
        coEvery { segmentDao.getIncompleteSegments() } returns listOf(live)

        segmentManager.cleanUpSegments(liveSegmentId = live.id)

        coVerify(exactly = 0) { segmentDao.delete(any()) }
        coVerify(exactly = 0) { segmentDao.update(any()) }
        assertTrue(File(live.filePath).exists())
    }

    /** Outside the service the caller cannot name the live row, so it must not run at all. */
    @Test
    fun `nothing is cleaned up when the caller refuses under the lock`() = runTest {
        val orphan = orphanWithFiles("would-be-live")
        coEvery { segmentDao.getIncompleteSegments() } returns listOf(orphan)

        val ran = segmentManager.cleanUpSegments(liveSegmentId = null) { false }

        assertFalse(ran)
        coVerify(exactly = 0) { segmentDao.getIncompleteSegments() }
        coVerify(exactly = 0) { segmentDao.delete(any()) }
        coVerify(exactly = 0) { segmentDao.getSegmentsOlderThan(any()) }
    }

    /**
     * An app-start cleanup checks that recording is off and then works through the rows. A
     * service starting in between must not get its first row in before that cleanup is done, or
     * the cleanup would find the live row and discard it as an orphan.
     */
    @Test
    fun `a new segment row waits for a cleanup already running`() = runTest {
        val events = mutableListOf<String>()
        coEvery { segmentDao.getIncompleteSegments() } coAnswers {
            delay(1_000)
            events += "cleanup listed rows"
            emptyList()
        }
        coEvery { segmentDao.insert(any()) } answers { events += "row inserted" }

        val cleanup = launch { segmentManager.cleanUpSegments(liveSegmentId = null) }
        runCurrent()
        val insert = launch { segmentManager.createSegmentEntry(segmentManager.prepareSegment(1L)) }
        advanceUntilIdle()
        cleanup.join()
        insert.join()

        assertEquals(listOf("cleanup listed rows", "row inserted"), events)
    }

    @Test
    fun `getSegmentsInRange delegates to dao`() = runTest {
        val segments = listOf(
            SegmentEntity(
                id = "1", filePath = "", waveformPath = "",
                startTime = 1000, endTime = 61000, durationMs = 60000, isComplete = true
            )
        )
        coEvery { segmentDao.getSegmentsInRange(500, 62000) } returns segments

        val result = segmentManager.getSegmentsInRange(500, 62000)
        assertEquals(1, result.size)
        assertEquals("1", result[0].id)
    }

    @Test
    fun `segment duration constant is 1 minute`() {
        assertEquals(60_000L, SegmentManager.SEGMENT_DURATION_MS)
    }

    @Test
    fun `buffer duration constant is 24 hours`() {
        assertEquals(24 * 60 * 60 * 1000L, SegmentManager.BUFFER_DURATION_MS)
    }

    /**
     * `discardSegment` reclaims a segment that was reserved but never recorded (#48).
     * `pruneOldSegments` only deletes *complete* rows, so without this the row and its empty file
     * would outlive the install — and an incomplete row matches every later range query.
     */
    @Test
    fun `discardSegment deletes the row and both files`() = runTest {
        val audio = tempFolder.newFile("segment.m4a")
        val waveform = tempFolder.newFile("waveform.bin")
        val segment = segmentEntity(audio.absolutePath, waveform.absolutePath)
        coEvery { segmentDao.getById(segment.id) } returns segment

        segmentManager.discardSegment(segment.id)

        coVerify { segmentDao.delete(segment) }
        assertFalse("The audio file was left behind", audio.exists())
        assertFalse("The waveform file was left behind", waveform.exists())
    }

    @Test
    fun `discardSegment does nothing when the row is gone`() = runTest {
        coEvery { segmentDao.getById("missing") } returns null

        segmentManager.discardSegment("missing")

        coVerify(exactly = 0) { segmentDao.delete(any()) }
    }

    /** A segment that failed before its file existed must still have its row reclaimed. */
    @Test
    fun `discardSegment deletes the row even when the files never existed`() = runTest {
        val segment = segmentEntity(
            audioPath = tempFolder.root.resolve("never-written.m4a").absolutePath,
            waveformPath = tempFolder.root.resolve("never-written.bin").absolutePath
        )
        coEvery { segmentDao.getById(segment.id) } returns segment

        segmentManager.discardSegment(segment.id)

        coVerify { segmentDao.delete(segment) }
    }

    private fun orphanWithFiles(name: String, startTime: Long = 1_000L) = SegmentEntity(
        id = "$name-id",
        filePath = tempFolder.newFile("$name.m4a").absolutePath,
        waveformPath = tempFolder.newFile("$name.bin").absolutePath,
        startTime = startTime,
        endTime = 0L,
        durationMs = 0L,
        isComplete = false
    )

    private fun segmentEntity(audioPath: String, waveformPath: String) = SegmentEntity(
        id = "segment-id",
        filePath = audioPath,
        waveformPath = waveformPath,
        startTime = 1_000L,
        endTime = 0L,
        durationMs = 0L,
        isComplete = false
    )
}

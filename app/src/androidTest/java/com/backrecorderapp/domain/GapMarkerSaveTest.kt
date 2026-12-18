package com.backrecorderapp.domain

import android.media.MediaExtractor
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.backrecorderapp.R
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.service.recorder.FakeAudioRecorder
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.clearRecordedState
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import javax.inject.Inject

/**
 * Record, stop, record, save across the gap (#239): the saved file holds both sessions with the
 * gap marker between them, and a save that spans no gap holds no marker. `MediaMuxer` and
 * `MediaExtractor` do not run on the JVM, so this is the only place the join itself is checked.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class GapMarkerSaveTest {

    @Inject lateinit var saveRecordingUseCase: SaveRecordingUseCase
    @Inject lateinit var segmentDao: SegmentDao

    private val outputs = mutableListOf<File>()

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val cleanUp = cleanUpRule(hiltRule) {
        clearRecordedState(segmentDao)
        outputs.forEach { it.delete() }
    }

    @Test
    fun aSaveAcrossAPauseHoldsBothSessionsAndTheMarkerBetweenThem() = runBlocking {
        val start = System.currentTimeMillis() - 2 * HOUR_MS
        val first = recordSegment(start)
        val second = recordSegment(start + HOUR_MS)

        val saved = save(first.startTime, second.endTime)

        val expectedUs = durationUs(File(first.filePath)) + markerDurationUs() + durationUs(File(second.filePath))
        assertEquals(expectedUs.toDouble(), durationUs(saved).toDouble(), TOLERANCE_US.toDouble())
    }

    @Test
    fun aSaveWithNoPauseHoldsNoMarker() = runBlocking {
        val start = System.currentTimeMillis() - 2 * HOUR_MS
        val first = recordSegment(start)
        val second = recordSegment(first.endTime + 5)

        val saved = save(first.startTime, second.endTime)

        val expectedUs = durationUs(File(first.filePath)) + durationUs(File(second.filePath))
        assertEquals(expectedUs.toDouble(), durationUs(saved).toDouble(), TOLERANCE_US.toDouble())
    }

    /**
     * Where the start handle lands when it is pushed back out of a pause: exactly on the earlier
     * session's end. That session's last segment matches the range query and would be trimmed to
     * nothing, which the muxer refuses.
     */
    @Test
    fun aSaveStartingExactlyOnASessionsEndHoldsOnlyTheAudioAfterIt() = runBlocking {
        val start = System.currentTimeMillis() - 2 * HOUR_MS
        val first = recordSegment(start)
        val second = recordSegment(start + HOUR_MS)

        val saved = save(first.endTime, second.endTime)

        assertEquals(
            durationUs(File(second.filePath)).toDouble(),
            durationUs(saved).toDouble(),
            TOLERANCE_US.toDouble()
        )
    }

    private suspend fun save(start: Long, end: Long): File {
        val output = File(appContext.cacheDir, "gap_marker_save_${UUID.randomUUID()}.m4a").also { outputs += it }
        val result = saveRecordingUseCase.execute(start, end, Uri.fromFile(output))
        assertEquals(SaveResult.Success, result)
        assertTrue("Nothing was written", output.length() > 0)
        return output
    }

    /** A real segment file of [SEGMENT_AUDIO_MS] and its row, starting at [startTime]. */
    private suspend fun recordSegment(startTime: Long): SegmentEntity {
        val dir = File(appContext.cacheDir, "segments").also { it.mkdirs() }
        val file = File(dir, "gap_${UUID.randomUUID()}.m4a")
        FakeAudioRecorder().apply {
            start(file)
            feed(SEGMENT_AUDIO_MS)
            stop()
        }
        val segment = SegmentEntity(
            id = UUID.randomUUID().toString(),
            filePath = file.absolutePath,
            waveformPath = File(dir, "${file.name}.bin").absolutePath,
            startTime = startTime,
            endTime = startTime + SEGMENT_AUDIO_MS,
            durationMs = SEGMENT_AUDIO_MS,
            isComplete = true
        )
        segmentDao.insert(segment)
        return segment
    }

    private fun markerDurationUs(): Long {
        val file = File(appContext.cacheDir, "marker_probe.m4a").also { outputs += it }
        appContext.resources.openRawResource(R.raw.gap_marker).use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        return durationUs(file)
    }

    /** One past the last sample's timestamp, which is what concatenation offsets the next file by. */
    private fun durationUs(file: File): Long {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            extractor.selectTrack(0)
            val buffer = ByteBuffer.allocate(64 * 1024)
            var last = 0L
            while (extractor.readSampleData(buffer, 0) > 0) {
                last = extractor.sampleTime
                extractor.advance()
            }
            return last
        } finally {
            extractor.release()
        }
    }

    private companion object {
        const val HOUR_MS = 60 * 60 * 1000L
        const val SEGMENT_AUDIO_MS = 2_000L

        /** A join adds a millisecond and an AAC frame is 64 ms at 16 kHz. */
        const val TOLERANCE_US = 150_000L
    }
}

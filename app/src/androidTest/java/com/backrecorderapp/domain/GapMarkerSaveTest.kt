package com.backrecorderapp.domain

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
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
import java.nio.ByteOrder
import java.util.UUID
import javax.inject.Inject
import kotlin.math.sqrt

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

        val tones = tonePitches(saved)
        assertEquals("Expected session, fall, rise, session: $tones", 4, tones.size)
        assertSweep(tones[1], fromHz = 880.0, toHz = 440.0)
        assertSweep(tones[2], fromHz = 440.0, toHz = 880.0)
    }

    /** The lengths differ enough that keeping the wrong side of either cut cannot pass. */
    @Test
    fun aSaveFromPartWayIntoOneSessionToPartWayIntoTheNextHoldsOnlyTheSelectedAudio() = runBlocking {
        val tailMs = 1_500L
        val headMs = 600L
        val start = System.currentTimeMillis() - 2 * HOUR_MS
        val first = recordSegment(start)
        val second = recordSegment(start + HOUR_MS)

        val saved = save(first.endTime - tailMs, second.startTime + headMs)

        val cutUs = (SEGMENT_AUDIO_MS - tailMs) * 1_000
        val expectedUs = durationUs(File(first.filePath)) - cutUs + markerDurationUs() + headMs * 1_000
        assertEquals(expectedUs.toDouble(), durationUs(saved).toDouble(), TOLERANCE_US.toDouble())

        val tones = tonePitches(saved)
        assertEquals("Expected tail, fall, rise, head: $tones", 4, tones.size)
        assertToneLasts(tailMs, tones[0])
        assertSweep(tones[1], fromHz = 880.0, toHz = 440.0)
        assertSweep(tones[2], fromHz = 440.0, toHz = 880.0)
        assertToneLasts(headMs, tones[3])
    }

    @Test
    fun aSaveAcrossTwoPausesHoldsAFullMarkerAtEach() = runBlocking {
        val start = System.currentTimeMillis() - 3 * HOUR_MS
        val sessions = List(3) { recordSegment(start + it * HOUR_MS) }

        val saved = save(sessions.first().startTime, sessions.last().endTime)

        val expectedUs = sessions.sumOf { durationUs(File(it.filePath)) } + 2 * markerDurationUs()
        assertEquals(expectedUs.toDouble(), durationUs(saved).toDouble(), TOLERANCE_US.toDouble())

        val tones = tonePitches(saved)
        assertEquals("Expected three sessions with a fall and a rise between each: $tones", 7, tones.size)
        for (fall in listOf(1, 4)) {
            assertSweep(tones[fall], fromHz = 880.0, toHz = 440.0)
            assertSweep(tones[fall + 1], fromHz = 440.0, toHz = 880.0)
        }
    }

    @Test
    fun theMarkerFallsThenRisesInFull() {
        val tones = tonePitches(markerFile())

        assertEquals("Expected a fall and a rise: $tones", 2, tones.size)
        assertSweep(tones[0], fromHz = 880.0, toHz = 440.0)
        assertSweep(tones[1], fromHz = 440.0, toHz = 880.0)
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

    private fun markerDurationUs(): Long = durationUs(markerFile())

    private fun markerFile(): File {
        val file = File(appContext.cacheDir, "marker_probe.m4a").also { outputs += it }
        appContext.resources.openRawResource(R.raw.gap_marker).use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        return file
    }

    private fun assertSweep(pitches: List<Double>, fromHz: Double, toHz: Double) {
        assertEquals("Start of $pitches", fromHz, pitches.first(), PITCH_TOLERANCE_HZ)
        assertEquals("End of $pitches", toHz, pitches.last(), PITCH_TOLERANCE_HZ)
    }

    private fun assertToneLasts(expectedMs: Long, pitches: List<Double>) {
        val lastsMs = pitches.size * PITCH_WINDOW_MS
        assertEquals("Length of the tone", expectedMs.toDouble(), lastsMs.toDouble(), TONE_LENGTH_TOLERANCE_MS)
    }

    /** The pitch of each audible window of [file], grouped into the tones that silence separates. */
    private fun tonePitches(file: File): List<List<Double>> {
        val tones = mutableListOf<MutableList<Double>>()
        var inTone = false
        for (window in decode(file).asList().chunked(PITCH_WINDOW_SAMPLES)) {
            val audible = sqrt(window.sumOf { it.toDouble() * it } / window.size) > TONE_RMS
            if (audible) {
                if (!inTone) tones += mutableListOf<Double>()
                pitchHz(window)?.let { tones.last() += it }
            }
            inTone = audible
        }
        return tones
    }

    /** From the spacing of rising zero crossings. */
    private fun pitchHz(window: List<Short>): Double? {
        val crossings = (1 until window.size).filter { window[it - 1] < 0 && window[it] >= 0 }
        if (crossings.size < 3) return null
        val periodSamples = (crossings.last() - crossings.first()).toDouble() / (crossings.size - 1)
        return FakeAudioRecorder.SAMPLE_RATE_HZ / periodSamples
    }

    private fun decode(file: File): ShortArray {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            extractor.selectTrack(0)
            val format = extractor.getTrackFormat(0)
            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()

            val pcm = mutableListOf<Short>()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var idleSpins = 0
            while (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) {
                if (!inputDone) {
                    val input = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (input >= 0) {
                        val size = extractor.readSampleData(decoder.getInputBuffer(input)!!, 0)
                        inputDone = size < 0
                        if (inputDone) {
                            decoder.queueInputBuffer(input, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        } else {
                            decoder.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val output = decoder.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                if (output < 0) {
                    check(++idleSpins < MAX_IDLE_SPINS) { "Decoder never signalled end-of-stream" }
                    continue
                }
                idleSpins = 0
                val samples = decoder.getOutputBuffer(output)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                repeat(info.size / Short.SIZE_BYTES) { pcm += samples.get() }
                decoder.releaseOutputBuffer(output, false)
            }
            return pcm.toShortArray()
        } finally {
            codec?.release()
            extractor.release()
        }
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

        /** The marker's pitch moves by about 45 Hz over one window. */
        const val PITCH_WINDOW_MS = 20
        const val PITCH_WINDOW_SAMPLES = FakeAudioRecorder.SAMPLE_RATE_HZ / 1_000 * PITCH_WINDOW_MS

        /** The encoder's lag of about 120 ms is silence at a file's start, and a cut lands on a 64 ms frame. */
        const val TONE_LENGTH_TOLERANCE_MS = 250.0

        /** A sweep's first and last full windows sit up to a window and a half from its ends. */
        const val PITCH_TOLERANCE_HZ = 80.0

        /** Below the marker's 2300, to skip the fades, where encoder noise swamps the pitch. */
        const val TONE_RMS = 1_500.0

        const val CODEC_TIMEOUT_US = 10_000L
        const val MAX_IDLE_SPINS = 500
    }
}

package com.backrecorderapp.domain

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.backrecorderapp.R
import com.backrecorderapp.data.cloud.SavedRecordingUploader
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.segment.SegmentManager
import com.backrecorderapp.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import javax.inject.Inject

interface RecordingFlusher {
    suspend fun flushCurrentSegment()
}

sealed class SaveResult {
    data object Success : SaveResult()
    data class UpgradeRequired(val reason: BlockReason) : SaveResult()
    /** [cause] is set when the failure was a throw, so it can be reported as a non-fatal (#129). */
    data class Error(val message: String, val cause: Throwable? = null) : SaveResult()
}

class SaveRecordingUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val segmentManager: SegmentManager,
    private val trimUseCase: TrimSegmentUseCase,
    private val subscriptionGate: SubscriptionGate,
    private val recordingFlusher: RecordingFlusher,
    private val savedRecordingUploader: SavedRecordingUploader,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) {

    companion object {
        private const val TAG = "SaveRecordingUseCase"

        private const val TRUNCATING_WRITE_MODE = "wt"

        private const val MAX_DISPLAY_NAME_LENGTH = 100
        private const val MAX_EXTENSION_LENGTH = 8
        private val ALLOWED_NAME_PUNCTUATION = setOf(' ', '.', '-', '_', '(', ')')

        /**
         * Upper bound on the flush handshake. The service normally answers in well under
         * a second; this only bounds the cases where it never answers at all, turning a
         * permanently hung save into a visible, retryable error (issue #47).
         */
        const val FLUSH_TIMEOUT_MS = 10_000L
    }

    /**
     * Trimming, [concatenateM4aFiles] and the SAF copy are seconds of blocking work and must stay
     * off the caller's thread whoever calls (issue #93); in production that is [SaveCoordinator]
     * on the application scope (#111).
     * `withContext` resumes the caller on its own dispatcher, so no caller needs a hop back.
     */
    suspend fun execute(startTime: Long, endTime: Long, outputUri: Uri): SaveResult =
        withContext(ioDispatcher) { performSave(startTime, endTime, outputUri) }

    private suspend fun performSave(startTime: Long, endTime: Long, outputUri: Uri): SaveResult {
        // Check subscription gate
        val gateResult = subscriptionGate.checkSaveAccess(startTime, endTime)
        if (gateResult is GateResult.Blocked) {
            return SaveResult.UpgradeRequired(gateResult.reason)
        }

        // Get overlapping segments
        var segments = overlapping(segmentManager.getSegmentsInRange(startTime, endTime), startTime, endTime)
        if (segments.isEmpty()) {
            return SaveResult.Error("No recorded data found for the selected time range")
        }

        // If any segment is still being recorded, its MP4 moov atom hasn't been
        // written yet — MediaExtractor cannot read it. Ask the recording service
        // to finalize the current segment, then clamp endTime and refetch so only
        // complete segments are processed.
        var effectiveEndTime = endTime
        if (segments.any { !it.isComplete }) {
            val flushMoment = System.currentTimeMillis()
            try {
                withTimeout(FLUSH_TIMEOUT_MS) {
                    recordingFlusher.flushCurrentSegment()
                }
            } catch (e: TimeoutCancellationException) {
                return SaveResult.Error(
                    "Timed out waiting for the in-progress recording to be finalized. " +
                        "Please try again.",
                    e
                )
            } catch (e: CancellationException) {
                // The caller's own cancellation — the save screen went away. Let it
                // propagate instead of reporting an error for a save nobody is waiting on.
                throw e
            } catch (e: Exception) {
                return SaveResult.Error("Failed to finalize in-progress recording: ${e.message}", e)
            }
            effectiveEndTime = minOf(endTime, flushMoment)
            segments = overlapping(
                segmentManager.getSegmentsInRange(startTime, effectiveEndTime),
                startTime,
                effectiveEndTime
            ).filter { it.isComplete }
            if (segments.isEmpty()) {
                return SaveResult.Error("No recorded data found for the selected time range")
            }
        }

        return try {
            if (segments.size == 1) {
                saveSingleSegment(segments[0], startTime, effectiveEndTime, outputUri)
            } else {
                saveMultipleSegments(segments, startTime, effectiveEndTime, outputUri)
            }
            SaveResult.Success
        } catch (e: Exception) {
            SaveResult.Error(e.message ?: "Unknown error while saving", e)
        }
    }

    /**
     * The query's bounds are inclusive, so a selection starting exactly on a session's end (where a
     * handle lands when it is pushed out of a pause, #239) also matches that session's last segment.
     * Trimmed to that instant it holds no samples, and the muxer refuses an empty track.
     */
    private fun overlapping(segments: List<SegmentEntity>, startTime: Long, endTime: Long) =
        segments.filter { !it.isComplete || (it.endTime > startTime && it.startTime < endTime) }

    private fun effectiveDurationMs(segment: SegmentEntity): Long {
        return if (segment.isComplete) {
            segment.durationMs
        } else {
            System.currentTimeMillis() - segment.startTime
        }
    }

    private fun saveSingleSegment(
        segment: SegmentEntity,
        startTime: Long,
        endTime: Long,
        outputUri: Uri
    ) {
        val inputFile = File(segment.filePath)
        val duration = effectiveDurationMs(segment)
        val startUs = ((startTime - segment.startTime) * 1000).coerceAtLeast(0)
        val endUs = ((endTime - segment.startTime) * 1000).coerceAtMost(duration * 1000)

        val tempFile = File(context.cacheDir, "temp_save_${System.currentTimeMillis()}.m4a")
        try {
            trimUseCase.trim(inputFile, tempFile, startUs, endUs)
            deliver(tempFile, outputUri)
        } finally {
            tempFile.delete()
        }
    }

    private fun saveMultipleSegments(
        segments: List<SegmentEntity>,
        startTime: Long,
        endTime: Long,
        outputUri: Uri
    ) {
        val tempFiles = mutableListOf<File>()
        val parts = mutableListOf<File>()
        try {
            // Trim first and last segments, copy middle ones as-is
            for ((index, segment) in segments.withIndex()) {
                val tempFile = File(context.cacheDir, "temp_seg_${index}_${System.currentTimeMillis()}.m4a")
                tempFiles.add(tempFile)

                val inputFile = File(segment.filePath)
                when (index) {
                    0 -> {
                        val duration = effectiveDurationMs(segment)
                        val startUs = ((startTime - segment.startTime) * 1000).coerceAtLeast(0)
                        val endUs = duration * 1000
                        trimUseCase.trim(inputFile, tempFile, startUs, endUs)
                    }
                    segments.lastIndex -> {
                        val duration = effectiveDurationMs(segment)
                        val endUs = ((endTime - segment.startTime) * 1000).coerceAtMost(duration * 1000)
                        trimUseCase.trim(inputFile, tempFile, 0, endUs)
                    }
                    else -> {
                        inputFile.copyTo(tempFile, overwrite = true)
                    }
                }
            }

            val marker by lazy { gapMarkerFile().also { tempFiles.add(it) } }
            for (part in partsWithGapMarkers(segments)) {
                parts += when (part) {
                    is SavePart.Segment -> tempFiles[part.index]
                    SavePart.GapMarker -> marker
                }
            }

            // Concatenate all temp files into final output
            val mergedFile = File(context.cacheDir, "merged_${System.currentTimeMillis()}.m4a")
            try {
                concatenateM4aFiles(parts, mergedFile)
                deliver(mergedFile, outputUri)
            } finally {
                mergedFile.delete()
            }
        } finally {
            tempFiles.forEach { it.delete() }
        }
    }

    /**
     * The tone played where the saved file crosses a pause (#239), so a listener knows time passed
     * between two sentences that now sit side by side. A pre-encoded resource in the segments' own
     * format (AAC-LC, 16 kHz mono, 32 kbps), so it is muxed like any segment: nothing is generated
     * or re-encoded at save time, and a file whose codec config differed from the first track's
     * would not play past the join. It falls 880 → 440 Hz, pauses, then rises 440 → 880 Hz, at
     * about -20 dBFS and well clear of the ~1.4 kHz beep some phones use to announce that a call is
     * being recorded.
     */
    private fun gapMarkerFile(): File {
        val file = File(context.cacheDir, "temp_gap_marker_${System.currentTimeMillis()}.m4a")
        try {
            context.resources.openRawResource(R.raw.gap_marker).use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
        } catch (e: Throwable) {
            // Not yet in the save's temp list, so nothing else would delete it.
            file.delete()
            throw e
        }
        return file
    }

    private fun concatenateM4aFiles(inputFiles: List<File>, outputFile: File) {
        if (inputFiles.isEmpty()) return
        if (inputFiles.size == 1) {
            inputFiles[0].copyTo(outputFile, overwrite = true)
            return
        }

        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerTrackIndex = -1
        var timeOffset = 0L

        for (inputFile in inputFiles) {
            val extractor = MediaExtractor()
            extractor.setDataSource(inputFile.absolutePath)

            val trackIndex = findAudioTrack(extractor)
            if (trackIndex == null) {
                extractor.release()
                continue
            }
            extractor.selectTrack(trackIndex)

            val format = extractor.getTrackFormat(trackIndex)
            if (muxerTrackIndex == -1) {
                muxerTrackIndex = muxer.addTrack(format)
                muxer.start()
            }

            val bufferSize = format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024)
            val buffer = ByteBuffer.allocate(bufferSize)
            val bufferInfo = MediaCodec.BufferInfo()
            var lastSampleTime = 0L

            while (true) {
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = extractor.sampleTime + timeOffset
                bufferInfo.flags = extractor.sampleFlags
                lastSampleTime = extractor.sampleTime

                muxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo)
                extractor.advance()
            }

            // Add a small gap to avoid timestamp collision
            timeOffset += lastSampleTime + 1000

            extractor.release()
        }

        if (muxerTrackIndex != -1) {
            muxer.stop()
        }
        muxer.release()
    }

    private fun findAudioTrack(extractor: MediaExtractor): Int? {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) return i
        }
        return null
    }

    /**
     * Writes the finished recording to where the user pointed the picker, then hands the same
     * file to the Drive copy (issue #84).
     *
     * The hand-off comes last and cannot throw into the save: the local file is what the user
     * asked for, and a save that reported failure because a backup copy could not be queued
     * would be a worse outcome than no copy at all. [SavedRecordingUploader.enqueue] takes the
     * file over from here, which is why nothing below may read it again.
     */
    private fun deliver(sourceFile: File, destUri: Uri) {
        copyToUri(sourceFile, destUri)
        try {
            savedRecordingUploader.enqueue(sourceFile, displayNameOf(destUri))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not queue the saved recording for upload", e)
        }
    }

    /**
     * The name the user gave the file in the picker, so the Drive copy matches what they saved.
     *
     * The value comes from a content provider - possibly a third party's - and travels on into
     * Drive metadata and a notification, so it is bounded and stripped of control characters
     * rather than trusted. The fallback is a generated name, never the cache temp file's
     * (`temp_save_…`/`merged_…`), which would be meaningless to the person reading it.
     */
    private fun displayNameOf(uri: Uri): String {
        val name = try {
            context.contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read the saved file's display name", e)
            null
        }

        val sanitized = name
            ?.filter { it.isLetterOrDigit() || it in ALLOWED_NAME_PUNCTUATION }
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let { shortenKeepingExtension(it) }

        return sanitized ?: "recording_${System.currentTimeMillis()}.m4a"
    }

    /**
     * Truncating the whole string would cut a long name mid-stem and take `.m4a` with it, leaving
     * a Drive file nothing recognises as audio.
     */
    private fun shortenKeepingExtension(name: String): String {
        if (name.length <= MAX_DISPLAY_NAME_LENGTH) return name

        val extension = name.substringAfterLast('.', missingDelimiterValue = "")
            .takeIf { it.isNotEmpty() && it.length <= MAX_EXTENSION_LENGTH }
            ?.let { ".$it" }
            ?: ""

        return name.take(MAX_DISPLAY_NAME_LENGTH - extension.length).trim() + extension
    }

    private fun copyToUri(sourceFile: File, destUri: Uri) {
        // A provider may refuse the write by answering null. Letting `?.` swallow that reported
        // Success over a zero-byte file the picker had already created, left it on the user's
        // storage, and - once the Drive copy existed - uploaded the audio that was missing from
        // it. The save must fail instead, so the empty file is cleaned up and nothing is handed
        // to the uploader.
        val outputStream = openForWriting(destUri)
            ?: throw IOException("Could not open the chosen location for writing")

        outputStream.use { out ->
            sourceFile.inputStream().use { input ->
                input.copyTo(out)
            }
        }
    }

    /**
     * Asks for `"wt"` rather than the default `"w"` (issue #96): a `DocumentsProvider` is not
     * required to truncate on `"w"`, so a URI aimed at an existing, longer file would keep that
     * file's trailing bytes past the end of the new recording - a corrupt local `.m4a` while the
     * Drive copy of the same save is correct.
     *
     * The mode is optional for a provider to honour, and one that will not says so either by
     * throwing or by answering null, before any byte is written. Both fall back to the plain
     * write: a save that fails outright is a worse outcome than the stale tail this guards
     * against, and for a fresh picker file the two modes are indistinguishable.
     */
    private fun openForWriting(destUri: Uri): OutputStream? {
        val resolver = context.contentResolver
        val truncating = try {
            resolver.openOutputStream(destUri, TRUNCATING_WRITE_MODE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Destination would not open truncating; retrying with a plain write", e)
            null
        }
        return truncating ?: resolver.openOutputStream(destUri)
    }
}

internal sealed interface SavePart {
    data class Segment(val index: Int) : SavePart
    data object GapMarker : SavePart
}

/** [segments] in order, with a [SavePart.GapMarker] wherever recording paused between two of them. */
internal fun partsWithGapMarkers(segments: List<SegmentEntity>): List<SavePart> = buildList {
    segments.forEachIndexed { index, segment ->
        if (index > 0) {
            val previous = segments[index - 1]
            val previousEnd = if (previous.isComplete) previous.endTime else previous.startTime + previous.durationMs
            if (segment.startTime - previousEnd > RecordedTimeline.GAP_THRESHOLD_MS) add(SavePart.GapMarker)
        }
        add(SavePart.Segment(index))
    }
}

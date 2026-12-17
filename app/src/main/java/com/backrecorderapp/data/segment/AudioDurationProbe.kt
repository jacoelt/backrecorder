package com.backrecorderapp.data.segment

import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import javax.inject.Inject

/** Reads how much audio a segment file holds; null when the file cannot be read as audio. */
fun interface AudioDurationProbe {
    fun durationMs(file: File): Long?
}

/**
 * A file the recorder stopped cleanly has its MOOV atom and reports a duration. One cut short by a
 * process kill has none, and `MediaExtractor` either refuses it or finds no audio track (#195).
 */
class MediaExtractorDurationProbe @Inject constructor() : AudioDurationProbe {
    override fun durationMs(file: File): Long? {
        if (!file.isFile || file.length() == 0L) return null
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            (0 until extractor.trackCount)
                .map { extractor.getTrackFormat(it) }
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?.takeIf { it.containsKey(MediaFormat.KEY_DURATION) }
                ?.getLong(MediaFormat.KEY_DURATION)
                ?.let { it / 1_000 }
                ?.takeIf { it > 0 }
        } catch (e: Exception) {
            null
        } finally {
            extractor.release()
        }
    }
}

package com.backrecorderapp.data.segment

import android.content.Context
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.domain.RecordedTimeline
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SegmentManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val segmentDao: SegmentDao,
    private val durationProbe: AudioDurationProbe
) {
    companion object {
        const val SEGMENT_DURATION_MS = 60_000L // 1 minute
        /** How much **recorded** audio the buffer keeps, wherever in time it was recorded (#239). */
        const val BUFFER_DURATION_MS = 24 * 60 * 60 * 1000L

        /**
         * The oldest a segment may get, measured from when it was recorded (its end), whatever
         * [BUFFER_DURATION_MS] would allow. The audio is mostly other people's conversations, so
         * it is not kept longer than the "save it after it happened" promise needs; 72h covers a
         * weekend away from a service that died on Friday (#239).
         */
        const val MAX_SEGMENT_AGE_MS = 72 * 60 * 60 * 1000L
        private const val SEGMENT_DIR = "segments"
        private const val WAVEFORM_DIR = "waveforms"

        /** Immutable and thread-safe: segment files are named from `Dispatchers.Default`. */
        private val DATE_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US)
                .withZone(ZoneId.systemDefault())
    }

    /**
     * Held by every write that creates, closes or removes a row, so [cleanUpSegments] decides what
     * is an orphan against a table no one else is changing. In particular an app-start cleanup
     * checks that recording is off *under* this lock, and the service cannot insert its first row
     * until the lock is free — so that cleanup can never take a live row for an orphan.
     */
    private val housekeepingMutex = Mutex()

    private val segmentDir: File
        get() = File(context.cacheDir, SEGMENT_DIR).also { it.mkdirs() }

    private val waveformDir: File
        get() = File(context.cacheDir, WAVEFORM_DIR).also { it.mkdirs() }

    /**
     * A segment's id, start time and both of its file paths, minted together so they cannot
     * disagree. [createSegmentEntry] takes this whole object rather than loose strings, which is
     * what keeps a row's `filePath` pointing at the file its own id named.
     */
    data class NewSegment(
        val id: String,
        val startTime: Long,
        val audioFile: File,
        val waveformFile: File
    )

    /**
     * Reserves the id and both paths for a segment starting at [startTime].
     *
     * The filenames carry the id, not just the timestamp. A timestamp alone is second-resolution,
     * and a flush rotates a segment on demand: rotating one in the second it started would hand
     * the replacement the path of the segment just finalized, and its muxer would truncate that
     * audio to nothing while the finalized row still pointed there (#46).
     */
    fun prepareSegment(startTime: Long): NewSegment {
        val id = UUID.randomUUID().toString()
        val timestamp = DATE_FORMAT.format(Instant.ofEpochMilli(startTime))
        return NewSegment(
            id = id,
            startTime = startTime,
            audioFile = File(segmentDir, "segment_${timestamp}_$id.m4a"),
            waveformFile = File(waveformDir, "waveform_${timestamp}_$id.bin")
        )
    }

    suspend fun createSegmentEntry(newSegment: NewSegment): SegmentEntity = housekeepingMutex.withLock {
        val segment = SegmentEntity(
            id = newSegment.id,
            filePath = newSegment.audioFile.absolutePath,
            waveformPath = newSegment.waveformFile.absolutePath,
            startTime = newSegment.startTime,
            endTime = 0,
            durationMs = 0,
            isComplete = false
        )
        segmentDao.insert(segment)
        segment
    }

    suspend fun finalizeSegment(segmentId: String, endTime: Long) = housekeepingMutex.withLock {
        val segment = segmentDao.getById(segmentId) ?: return@withLock
        // A stopped instance's close can land after a restart's cleanup already repaired this row
        // from the file's own duration; stamping "now" over it would stretch it into the new session.
        if (segment.isComplete) return@withLock
        finalize(segment, endTime)
    }

    private suspend fun finalize(segment: SegmentEntity, endTime: Long) {
        segmentDao.update(
            segment.copy(
                endTime = endTime,
                durationMs = endTime - segment.startTime,
                isComplete = true
            )
        )
    }

    /**
     * Removes a segment's row and both of its files.
     *
     * For a segment that was reserved but never actually recorded: `pruneOldSegments` only deletes
     * *complete* rows, so without this an abandoned segment's row and its empty `.m4a` would stay
     * until [cleanUpSegments] next ran, matched by every `getSegmentsInRange` in the meantime.
     */
    suspend fun discardSegment(segmentId: String) = housekeepingMutex.withLock {
        val segment = segmentDao.getById(segmentId) ?: return@withLock
        delete(segment)
    }

    private suspend fun delete(segment: SegmentEntity) {
        File(segment.filePath).delete()
        File(segment.waveformPath).delete()
        segmentDao.delete(segment)
    }

    /**
     * The one place the buffer is tidied: orphan rows are repaired or discarded, then old segments
     * are pruned. Returns false, having done nothing, when [proceed] refuses under the lock.
     *
     * **An orphan is any incomplete row other than [liveSegmentId], whatever its age (#195).** It
     * has no audio the recorder is still writing, yet `getSegmentsInRange` matches it for every
     * range and the main screen's axis starts at it. Age cannot be the test: a row is live only
     * because the service names it, so how old an incomplete row is says nothing about whether it
     * is still being written.
     *
     * A file that reports a duration was stopped cleanly and keeps its audio, with `endTime` taken
     * from that duration since the clock that would have stamped it is long gone. A file that does
     * not (a process kill cuts it before the MOOV atom) is discarded with its waveform: at most the
     * minute that was being recorded.
     *
     * Callers must guarantee [liveSegmentId] is the only row being recorded into. The service
     * passes its own under its rotation lock; anything outside the service must pass a [proceed]
     * that is false while the service runs, since it cannot name the live row.
     */
    suspend fun cleanUpSegments(
        liveSegmentId: String?,
        proceed: () -> Boolean = { true }
    ): Boolean = housekeepingMutex.withLock {
        if (!proceed()) return@withLock false
        for (orphan in segmentDao.getIncompleteSegments()) {
            if (orphan.id == liveSegmentId) continue
            val durationMs = durationProbe.durationMs(File(orphan.filePath))
            if (durationMs != null) {
                finalize(orphan, orphan.startTime + durationMs)
            } else {
                delete(orphan)
            }
        }
        pruneOldSegments()
        true
    }

    private suspend fun pruneOldSegments() {
        segmentsToPrune(segmentDao.getCompleteSegments(), System.currentTimeMillis())
            .forEach { delete(it) }
    }

    /** Complete segments, oldest first: what retention is decided on. */
    suspend fun getCompleteSegments(): List<SegmentEntity> = segmentDao.getCompleteSegments()

    suspend fun getSegmentsInRange(startTime: Long, endTime: Long): List<SegmentEntity> {
        return segmentDao.getSegmentsInRange(startTime, endTime)
    }

    /**
     * Recorded audio from [startTime] to the newest end, the open segment counted up to [now]:
     * what the free plan's "last 15 minutes" is measured against (#239).
     */
    suspend fun recordedMsSince(startTime: Long, now: Long): Long =
        RecordedTimeline.of(segmentDao.getSegmentsInRange(startTime, Long.MAX_VALUE), now)
            .recordedBetween(startTime, Long.MAX_VALUE)

    fun getAllSegments(): Flow<List<SegmentEntity>> {
        return segmentDao.getAllSegments()
    }

    suspend fun newestPendingUpload(excludedIds: Collection<String>): SegmentEntity? =
        segmentDao.getNewestPendingUpload(excludedIds)

    suspend fun oldestPendingUpload(excludedIds: Collection<String>): SegmentEntity? =
        segmentDao.getOldestPendingUpload(excludedIds)

    suspend fun markAsUploaded(segmentId: String, cloudFileId: String) {
        val segment = segmentDao.getById(segmentId) ?: return
        segmentDao.update(segment.copy(cloudUploaded = true, cloudFileId = cloudFileId))
    }
}

/**
 * Which of the complete segments [complete] retention deletes at [now] (#239): every one whose end
 * is older than [SegmentManager.MAX_SEGMENT_AGE_MS], and every one beyond the newest
 * [SegmentManager.BUFFER_DURATION_MS] of recorded audio. The second rule counts recorded time, not
 * the clock, so a stop does not eat the buffer: audio recorded before a three-hour pause is still
 * there afterwards. Incomplete rows are never pruned here; the orphan repair owns them (#195).
 */
internal fun segmentsToPrune(complete: List<SegmentEntity>, now: Long): List<SegmentEntity> {
    val ageCutoff = now - SegmentManager.MAX_SEGMENT_AGE_MS
    var kept = 0L
    return complete.sortedByDescending { it.startTime }.filter { segment ->
        kept += segment.durationMs
        segment.endTime < ageCutoff || kept > SegmentManager.BUFFER_DURATION_MS
    }
}

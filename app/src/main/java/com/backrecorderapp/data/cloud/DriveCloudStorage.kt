package com.backrecorderapp.data.cloud

import android.util.Log
import com.google.api.client.http.FileContent
import com.google.api.client.http.HttpResponseException
import com.google.api.services.drive.Drive
import com.google.api.services.drive.DriveRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** The folders this app owns on Drive, resolved together so they cannot disagree. */
data class DriveFolders(val rootId: String, val stagingId: String)

@Singleton
class DriveCloudStorage @Inject constructor(
    private val driveAuthManager: DriveAuthManager
) {
    companion object {
        private const val TAG = "DriveCloudStorage"
        private const val ROOT_FOLDER = "BackRecorder"
        private const val STAGING_FOLDER = "staging"

        /**
         * Private metadata key carrying the id of the upload run that created a saved recording,
         * so a retry can ask Drive whether its own earlier attempt landed (#92).
         */
        private const val UPLOAD_RUN_KEY = "uploadRunId"

        /** Drive's own mime type for folders. Staging listings must exclude them. */
        private const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"

        /** Drive caps `files.list` at 1000 per page; ask for the maximum to keep round-trips low. */
        private const val PAGE_SIZE = 1000

        /**
         * A healthy staging folder holds ~1440 one-minute segments, so twenty pages is far more
         * headroom than any real backlog needs. The cap stops a pathologically large folder from
         * holding every id in memory and spending the whole API quota inside one sync tick.
         */
        private const val MAX_PAGES = 20

        /** Recovery moves are two write requests per file; pace them so Drive does not throttle. */
        private const val RECOVERY_BATCH_SIZE = 50
        private const val RECOVERY_BATCH_PAUSE_MS = 1_000L

        /**
         * Applies **per resolved address**, and googleapis.com resolves to about sixteen, so the
         * client's 20s default is minutes on a network that drops packets (#199).
         * [SavedRecordingUploader] bounds the wait; this has to be short enough for that wait to
         * get past several dead addresses (broken IPv6) to a working one, and it also shortens
         * an abandoned probe's life.
         */
        private const val PROBE_CONNECT_TIMEOUT_MS = 3_000
    }

    private val drive: Drive? get() = driveAuthManager.drive

    private val folderMutex = Mutex()

    private var cachedFolders: DriveFolders? = null
    private var cachedGrantGeneration = -1

    val isInitialized: Boolean get() = drive != null

    /**
     * Resolves (creating if needed) `BackRecorder/staging`, or null when Drive is unauthorized.
     *
     * Callers must use the returned ids and never re-read a cached field afterwards. The cache is
     * keyed to [DriveAuthManager.grantGeneration], so a reconnect - possibly to a different
     * account - can invalidate it between this call and the use. Writing to a stale id would
     * silently target the previous account's folder; writing to a null one drops the file into
     * the root of the user's Drive, where nothing here can ever find or clean it up again.
     */
    suspend fun ensureFolderStructure(): DriveFolders? = withContext(Dispatchers.IO) {
        val drive = drive ?: return@withContext null

        folderMutex.withLock {
            val generation = driveAuthManager.grantGeneration
            if (generation != cachedGrantGeneration) {
                cachedFolders = null
                cachedGrantGeneration = generation
            }

            cachedFolders?.let { return@withLock it }

            val rootId = getOrCreateFolder(drive, ROOT_FOLDER, null)
            val stagingId = getOrCreateFolder(drive, STAGING_FOLDER, rootId)
            DriveFolders(rootId, stagingId).also { cachedFolders = it }
        }
    }

    suspend fun uploadSegment(file: File): String? {
        val folders = ensureFolderStructure() ?: return null
        return withContext(Dispatchers.IO) {
            uploadFile(file, folders.stagingId, file.name, uploadRunId = null)
        }
    }

    /**
     * Uploads a finished recording the user saved, under [displayName], to `BackRecorder/` itself.
     *
     * Deliberately not into `staging`: [listStagingFiles] and the buffer cleanup delete anything
     * in there by the buffer's retention rules (newest 24h of audio, nothing older than 72h), so
     * a saved recording placed in staging would be destroyed within days - the one outcome a
     * backup copy must never have.
     */
    suspend fun uploadSavedRecording(
        file: File,
        displayName: String,
        uploadRunId: String
    ): String? {
        val folders = ensureFolderStructure() ?: return null
        return withContext(Dispatchers.IO) {
            uploadFile(file, folders.rootId, displayName, uploadRunId)
        }
    }

    /**
     * The id of the copy the upload run [uploadRunId] already put on Drive, or null.
     *
     * The run stamps its own id on the file as it creates it, so this asks Drive a question with
     * exactly one right answer. Identifying the copy by what it *looks* like instead - its name
     * and byte length - cannot work here: the name is whatever the user typed in the picker and
     * is freely repeatable, and size discriminates far less than it appears to, because this app
     * records at a fixed 32 kbps and its selections are minute-quantised, so two different
     * recordings of equal duration plausibly share a byte length. A match on those would report
     * an unrelated recording's copy as this one's backup and drop it silently, which is worse
     * than the duplicate being prevented. A timestamp bound narrows that but cannot close it,
     * since it weighs the device's clock against Drive's and leaves concurrent saves overlapping.
     *
     * `appProperties` is private to this app and searchable under the narrow `drive.file` scope
     * already in use.
     *
     * It resolves no folder: the run id is the whole identity, and an abandoned probe must not
     * be left holding [folderMutex] (#199).
     *
     * Reconciliation is deliberately out of scope: when a `files.list` lags a fresh commit badly
     * enough that a retry uploads anyway, two files end up carrying the same run id and this
     * returns one of them. Tidying that up means deleting from the user's Drive on the strength
     * of a listing that has already proved unreliable, which is a worse trade than the duplicate.
     */
    suspend fun findSavedRecording(uploadRunId: String): String? = withContext(Dispatchers.IO) {
        val drive = drive ?: return@withContext null

        val result = drive.files().list()
            .setQ(
                "appProperties has { key='$UPLOAD_RUN_KEY' and " +
                    "value='${escapeQueryLiteral(uploadRunId)}' } and trashed = false"
            )
            .setFields("files(id)")
            .executeAsProbe()

        result.files?.firstOrNull()?.id
    }

    /**
     * Returns once Drive has answered a request that changes nothing, and throws otherwise, so a
     * caller can find out that the network is dead before committing a transfer to it (#199).
     * With no Drive client it returns without asking, and the upload that follows reports that.
     */
    suspend fun checkReachable() {
        withContext(Dispatchers.IO) {
            drive?.about()?.get()?.setFields("kind")?.executeAsProbe()
        }
    }

    /** `execute()` with a shorter connect timeout, which only the built HTTP request exposes. */
    private inline fun <reified T> DriveRequest<T>.executeAsProbe(): T =
        buildHttpRequest()
            .setConnectTimeout(PROBE_CONNECT_TIMEOUT_MS)
            .execute()
            .parseAs(T::class.java)

    /**
     * [uploadRunId] is required rather than defaulted, so a new saved-recording call site cannot
     * silently produce a file [findSavedRecording] can never match - the same reason #98 refuses
     * a default for its `complimentary` flag. Segments pass null: nothing probes for them.
     */
    private fun uploadFile(
        file: File,
        parentFolderId: String,
        displayName: String,
        uploadRunId: String?
    ): String? {
        val drive = drive ?: return null

        val metadata = com.google.api.services.drive.model.File().apply {
            name = displayName
            parents = listOf(parentFolderId)
            if (uploadRunId != null) {
                appProperties = mapOf(UPLOAD_RUN_KEY to uploadRunId)
            }
        }

        val mediaContent = FileContent("audio/mp4", file)
        val uploaded = drive.files().create(metadata, mediaContent)
            .setFields("id")
            .execute()

        return uploaded.id
    }

    suspend fun deleteFile(fileId: String) = withContext(Dispatchers.IO) {
        drive?.files()?.delete(fileId)?.execute()
        Unit
    }

    /**
     * Moves [fileIds] out of staging into a recovery folder, returning how many no longer need
     * moving - those relocated, plus any that had no parent to move out of - so the caller can
     * tell a partial run from a complete one and retry the remainder.
     *
     * The recovery folder is created under the root, not inside staging: anything inside staging
     * is fair game for [listStagingFiles] and the buffer cleanup, which would delete the folder -
     * and every recording the user was just told had been preserved in it - once it aged past the
     * buffer window.
     */
    suspend fun moveToRecoveryFolder(
        fileIds: List<String>,
        recoveryFolderName: String
    ): Int = withContext(Dispatchers.IO) {
        val folders = ensureFolderStructure() ?: return@withContext 0
        val drive = drive ?: return@withContext 0

        val recoveryFolderId = getOrCreateFolder(drive, recoveryFolderName, folders.rootId)

        var handled = 0
        val batches = fileIds.chunked(RECOVERY_BATCH_SIZE)
        batches.forEachIndexed { index, batch ->
            for (fileId in batch) {
                try {
                    val file = drive.files().get(fileId).setFields("parents").execute()
                    val previousParents = file.parents?.joinToString(",")
                    if (previousParents.isNullOrBlank()) {
                        // Nothing to move it out of. Counted as handled so one orphan cannot
                        // hold the caller at "incomplete" and re-run this scan forever.
                        Log.w(TAG, "Stale file has no parent to move it out of; skipping")
                        handled++
                        continue
                    }

                    drive.files().update(fileId, null)
                        .setAddParents(recoveryFolderId)
                        .setRemoveParents(previousParents)
                        .execute()
                    handled++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: HttpResponseException) {
                    // 401/403 are not per-file problems - the whole run is doomed until the user
                    // reconnects or the quota clears, so let the sync loop see and classify it.
                    if (e.statusCode == 401 || e.statusCode == 403) throw e
                    Log.e(TAG, "Failed to move a stale file into the recovery folder", e)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to move a stale file into the recovery folder", e)
                }
            }
            if (index < batches.lastIndex) delay(RECOVERY_BATCH_PAUSE_MS)
        }
        handled
    }

    /**
     * Lists every staging file, oldest first.
     *
     * Paginates deliberately: a full 24h buffer is ~1440 one-minute segments, so a single
     * unpaginated page silently hides everything past the first 1000 and cleanup then never
     * catches up. Keep the loop.
     *
     * Folders are excluded from the query. A recovery folder listed here would be treated as an
     * ordinary aged segment and deleted along with everything inside it.
     */
    suspend fun listStagingFiles(): List<DriveFileInfo> = withContext(Dispatchers.IO) {
        val folders = ensureFolderStructure() ?: return@withContext emptyList()
        val drive = drive ?: return@withContext emptyList()

        val files = mutableListOf<DriveFileInfo>()
        var pageToken: String? = null
        var pages = 0

        do {
            val result = drive.files().list()
                .setQ(
                    "'${folders.stagingId}' in parents and trashed = false " +
                        "and mimeType != '$FOLDER_MIME_TYPE'"
                )
                .setFields("nextPageToken, files(id, name, createdTime)")
                .setOrderBy("createdTime")
                .setPageSize(PAGE_SIZE)
                .setPageToken(pageToken)
                .execute()

            result.files?.forEach { file ->
                // A missing createdTime read as the epoch would make a freshly uploaded segment
                // look older than the whole buffer window, and cleanup would delete it on the
                // very next pass. Skipping it costs one retained file; defaulting costs the file.
                val createdTime = file.createdTime?.value
                if (createdTime == null) {
                    Log.w(TAG, "Skipping a staging file with no createdTime")
                } else {
                    files += DriveFileInfo(
                        id = file.id,
                        createdTime = createdTime,
                        recordedTime = minOf(recordedTimeFromName(file.name) ?: createdTime, createdTime)
                    )
                }
            }

            pages++
            pageToken = result.nextPageToken?.takeIf { it.isNotEmpty() }
            if (pageToken != null && pages >= MAX_PAGES) {
                Log.w(TAG, "Stopping staging listing at $MAX_PAGES pages (${files.size} files)")
                pageToken = null
            }
        } while (pageToken != null)

        files
    }

    /**
     * Drive's query language quotes literals with `'`, so a name containing one would break out
     * of the literal and could match - and then write to - the wrong folder.
     */
    private fun escapeQueryLiteral(value: String): String =
        value.replace("""\""", """\\""").replace("'", """\'""")

    private fun getOrCreateFolder(drive: Drive, name: String, parentId: String?): String {
        val escapedName = escapeQueryLiteral(name)
        val query = buildString {
            append("name = '$escapedName' and mimeType = '$FOLDER_MIME_TYPE' and trashed = false")
            if (parentId != null) {
                append(" and '$parentId' in parents")
            }
        }

        val existing = drive.files().list()
            .setQ(query)
            .setFields("files(id)")
            .execute()

        if (existing.files?.isNotEmpty() == true) {
            return existing.files[0].id
        }

        val folderMetadata = com.google.api.services.drive.model.File().apply {
            this.name = name
            this.mimeType = FOLDER_MIME_TYPE
            if (parentId != null) {
                this.parents = listOf(parentId)
            }
        }

        val folder = drive.files().create(folderMetadata)
            .setFields("id")
            .execute()

        return folder.id
    }
}

/**
 * [recordedTime] is when the segment was recorded, which retention ages by (#239); a staging
 * listing has only the upload time, so it is read from the segment's own file name and is never
 * later than the upload.
 */
data class DriveFileInfo(
    val id: String,
    val createdTime: Long,
    val recordedTime: Long = createdTime
)

private val SEGMENT_NAME_TIMESTAMP = Regex("""segment_(\d{8}_\d{6})_""")

/** The segment's start from its file name (`SegmentManager.prepareSegment`), or null. */
internal fun recordedTimeFromName(name: String?): Long? {
    val stamp = name?.let { SEGMENT_NAME_TIMESTAMP.find(it) }?.groupValues?.get(1) ?: return null
    return try {
        DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US)
            .withZone(ZoneId.systemDefault())
            .parse(stamp, Instant::from)
            .toEpochMilli()
    } catch (e: DateTimeParseException) {
        null
    }
}

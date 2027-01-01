package com.backrecorderapp.data.cloud

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.billing.FakeBillingRepository
import com.backrecorderapp.data.billing.SubscriptionStatus
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.CloudUploadMode
import com.backrecorderapp.service.RecordingService
import com.backrecorderapp.service.recorder.FakeAudioRecorderFactory
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.STATE_TIMEOUT_MS
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.awaitRecordingService
import com.backrecorderapp.testing.awaitUntil
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.clearRecordedState
import com.backrecorderapp.testing.createNotificationChannels
import com.backrecorderapp.testing.stopRecordingAndSettle
import com.backrecorderapp.ui.NotificationTaps
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import java.io.File
import javax.inject.Inject

/**
 * The Drive sync flow, end to end against [FakeDriveServer].
 *
 * Everything between the grant and the wire is the production code: [DriveAuthManager]'s state
 * machine and token cache, the real reflective Drive client, [DriveCloudStorage]'s folder
 * resolution and [com.backrecorderapp.data.cloud.CloudSyncManager]'s loop, gated by the real
 * [com.backrecorderapp.domain.SubscriptionGate]. Only three things are faked: who grants the token,
 * where the client points, and what billing answers (that one through `FakeBillingRepository` from
 * jacoelt/backrecorder#41) — all three are impossible on a CI emulator.
 *
 * The segments that upload are real MP4s written by the recorder fake from jacoelt/backrecorder#38,
 * so this proves the whole chain a user's recording actually travels.
 *
 * What each test is defending, in order of how expensive the bug would be:
 * 1. a `recovery_<timestamp>` folder created **inside** `staging`, where buffer cleanup deletes it
 *    and every recording the user was told had been rescued;
 * 2. a folder id cached across a reconnect to a different account, which uploads one user's
 *    recordings into another account's Drive or into nowhere at all;
 * 3. a rejected token that is replayed rather than refreshed, which stops sync silently;
 * 4. segments that never reach `staging` at all.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class DriveSyncE2eTest {

    @Inject lateinit var server: FakeDriveServer
    @Inject lateinit var authorizationClient: FakeDriveAuthorizationClient
    @Inject lateinit var billing: FakeBillingRepository
    @Inject lateinit var driveAuthManager: DriveAuthManager
    @Inject lateinit var driveCloudStorage: DriveCloudStorage
    @Inject lateinit var cloudSyncManager: CloudSyncManager
    @Inject lateinit var savedRecordingUploader: SavedRecordingUploader
    @Inject lateinit var recorderFactory: FakeAudioRecorderFactory
    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var segmentDao: SegmentDao

    private var scenario: ActivityScenario<MainActivity>? = null
    private val preferences = PreferenceSnapshot()

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    /** The microphone foreground service type needs RECORD_AUDIO even with a faked recorder. */
    @get:Rule(order = 1)
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS
    )

    /**
     * Everything this class touches is process-wide and outlives it: `FakeCloudModule` installs
     * the Drive fakes for **every** instrumented test, `AppPreferences` is one DataStore, and
     * `RecordingService`'s state is static. So teardown does not just tidy up — it has to put the
     * fakes back to the state an unrelated later test expects, above all revoking the grant, or
     * that test opens Settings and finds a connected Drive account it never asked for.
     *
     * The order matters too: the sync loop is stopped and allowed to go quiet *before* the server
     * closes and the database is cleared, so a tick still in flight cannot write a row after the
     * clear or hit a half-shut server.
     *
     * See [cleanUpRule] for why this is a rule outside the seeding rule and not an `@After`.
     * Seeding here starts a server and grants tokens, so a half-finished seed is exactly the case
     * that most needs tearing down.
     */
    @get:Rule(order = 2)
    val cleanUpAfterwards = cleanUpRule(hiltRule) {
        try {
            cloudSyncManager.stopSync()
            runBlocking {
                stopRecordingAndSettle(recorderFactory)
                // The loop cancels, but a Drive call already blocked in the transport is not
                // interruptible; wait for the server to go quiet rather than race it.
                awaitDriveQuiet()
            }
        } finally {
            scenario?.close()
            scenario = null
            recorderFactory.reset()
            // stop() first: it waits for the handlers, so nothing can repopulate the reset map.
            server.stop()
            server.reset()
            authorizationClient.reset()
            billing.setUnresolved()
            clearRecordedState(segmentDao)
            runBlocking {
                preferences.restoreAll()
                // Clears the session and the pinned account from DataStore. In the `finally` on
                // purpose: a pin surviving this class changes `authorizationRequest()` for every
                // later test in the process.
                driveAuthManager.signOut()
            }
        }
    }

    /**
     * Seeding happens here rather than in `@Before`: the activity is launched by the tests
     * themselves, but DataStore, the Hilt singletons and the fake server all have to be in a known
     * state before anything touches them, and `NavGraph` reads `disclaimerAccepted` on its first
     * composition.
     */
    @get:Rule(order = 3)
    val injectAndSeed = object : ExternalResource() {
        override fun before() {
            server.reset()
            server.start()
            authorizationClient.reset()
            billing.setStatus(SubscriptionStatus.ACTIVE)
            recorderFactory.reset()
            createNotificationChannels()
            runBlocking {
                preferences.capture(
                    appPreferences.disclaimerAccepted,
                    appPreferences::setDisclaimerAccepted
                )
                preferences.capture(
                    appPreferences.cloudUploadMode,
                    appPreferences::setCloudUploadMode
                )
                preferences.capture(
                    appPreferences.pendingRecoveryFolder,
                    appPreferences::setPendingRecoveryFolder
                )
                appPreferences.setDisclaimerAccepted(false)
                appPreferences.setCloudUploadMode(CloudUploadMode.OFF)
                appPreferences.setPendingRecoveryFolder(null)
                // Clears the session *and* the pinned account, so each test starts able to
                // connect whichever account it wants. These are @Singleton and outlive a test.
                driveAuthManager.signOut()
            }
            clearRecordedState(segmentDao)
        }
    }

    /**
     * The headline flow: a recording made on this device ends up in `BackRecorder/staging`, byte
     * for byte, and the row that tracks it is marked with the id Drive gave back.
     */
    @Test
    fun aRecordedSegmentUploadsIntoStagingThroughTheSyncLoop() = runBlocking {
        authorize()
        val segmentFile = recordOneSegment()

        appPreferences.setCloudUploadMode(CloudUploadMode.ALWAYS_ON)
        cloudSyncManager.startSync()

        awaitUntil("The segment never reached the fake Drive", LOOP_TIMEOUT_MS) {
            server.entries().any { it.name == segmentFile.name }
        }

        val root = requireFolder(parentId = null, name = ROOT_FOLDER)
        val staging = requireFolder(parentId = root.id, name = STAGING_FOLDER)
        assertEquals(
            "staging must sit directly under $ROOT_FOLDER",
            listOf(root.id),
            staging.parents.toList()
        )

        val uploaded = server.entries().single { it.name == segmentFile.name }
        assertEquals(
            "The segment must be uploaded into staging, not anywhere else",
            listOf(staging.id),
            uploaded.parents.toList()
        )
        // Proves the real client actually streamed the file, rather than only its metadata.
        assertTrue(
            "The uploaded bytes do not match the segment on disk",
            segmentFile.readBytes().contentEquals(uploaded.content ?: ByteArray(0))
        )

        awaitUntil("The segment row was never marked uploaded", LOOP_TIMEOUT_MS) {
            segmentDao.getNewestPendingUpload(emptySet()) == null
        }
        val row = segmentDao.getAllSegments().first()
            .single { it.filePath == segmentFile.absolutePath }
        assertTrue("Segment row is not marked uploaded", row.cloudUploaded)
        assertEquals("Segment row holds the wrong Drive id", uploaded.id, row.cloudFileId)
    }

    /**
     * A segment recorded while a backlog is uploading reaches Drive ahead of what is left of it,
     * and the backlog still finishes (#288). One pass sends twenty, so a backlog of thirty leaves
     * ten for the pass that also finds the fresh segment.
     */
    @Test
    fun aFreshSegmentUploadsAheadOfTheRemainingBacklog() = runBlocking {
        authorize()
        val backlogStart = System.currentTimeMillis() - hours(2)
        repeat(30) { insertPendingSegment("backlog-$it", backlogStart + it * 60_000L) }

        appPreferences.setCloudUploadMode(CloudUploadMode.ALWAYS_ON)
        cloudSyncManager.startSync()
        awaitUntil("The first pass never uploaded its twenty segments", LOOP_TIMEOUT_MS) {
            uploadedSegmentNames().size == 20
        }

        insertPendingSegment("fresh", System.currentTimeMillis() - 60_000L)
        awaitUntil("The backlog never finished uploading", LOOP_TIMEOUT_MS) {
            segmentDao.getNewestPendingUpload(emptySet()) == null
        }

        val uploaded = uploadedSegmentNames()
        assertEquals("fresh.m4a", uploaded[20])
        assertEquals("Every segment must upload exactly once", 31, uploaded.size)
        assertEquals(31, uploaded.toSet().size)
    }

    /**
     * A `recovery_<timestamp>` folder is a sibling of `staging`, never a child: everything inside
     * `staging` is deleted once it ages past the 24h buffer, so a recovery folder placed there is
     * deleted with its contents — exactly the recordings the user was just told had been preserved.
     *
     * What this asserts, precisely: the folder's parent is the root and not `staging`; each rescued
     * file lives only in the recovery folder; and neither the folder nor its contents appears in
     * the staging listing that buffer cleanup works from. The last part is then checked by running
     * cleanup's own predicate — list staging, delete what is past the cutoff — and confirming the
     * rescued files survive it.
     */
    @Test
    fun aRecoveryFolderIsCreatedBesideStagingAndIsOutOfCleanupsReach() = runBlocking {
        authorize()
        val folders = driveCloudStorage.ensureFolderStructure()
        assertNotNull("Could not resolve the Drive folder structure", folders)
        val rootId = folders!!.rootId
        val stagingId = folders.stagingId

        // Four days old and spanning two hours: past the 72h limit (#239) and over the one-hour span
        // that makes CloudSyncManager rescue files instead of simply deleting them.
        val now = System.currentTimeMillis()
        val stale = listOf(
            server.seedFile("stale-a.m4a", stagingId, now - hours(96)),
            server.seedFile("stale-b.m4a", stagingId, now - hours(94))
        )

        appPreferences.setCloudUploadMode(CloudUploadMode.ALWAYS_ON)
        cloudSyncManager.startSync()

        awaitUntil("No recovery folder was ever created", LOOP_TIMEOUT_MS) {
            recoveryFolder() != null
        }
        val recovery = recoveryFolder()!!
        assertTrue(
            "Recovery folder '${recovery.name}' is not named recovery_<timestamp>",
            RECOVERY_FOLDER_NAME.matches(recovery.name)
        )

        assertEquals(
            "The recovery folder must be a sibling of staging, directly under $ROOT_FOLDER",
            listOf(rootId),
            recovery.parents.toList()
        )
        assertFalse(
            "The recovery folder is inside staging, where cleanup will delete it and everything " +
                "in it",
            stagingId in recovery.parents
        )

        awaitUntil("The stale files were never moved into the recovery folder", LOOP_TIMEOUT_MS) {
            stale.all { server.entry(it.id)?.parents?.contains(recovery.id) == true }
        }
        stale.forEach { file ->
            assertEquals(
                "A rescued file must live only in the recovery folder",
                listOf(recovery.id),
                server.entry(file.id)!!.parents.toList()
            )
        }

        // The listing buffer cleanup works from must not see the rescued files or their folder.
        val staging = driveCloudStorage.listStagingFiles().map { it.id }
        stale.forEach {
            assertFalse("A rescued file is still listed in staging", it.id in staging)
        }
        assertFalse("The recovery folder itself is listed in staging", recovery.id in staging)

        // Now do what cleanup does, for real, and check the rescue held.
        stagingFilesToPrune(driveCloudStorage.listStagingFiles(), System.currentTimeMillis())
            .forEach { driveCloudStorage.deleteFile(it.id) }

        assertNotNull("Buffer cleanup deleted the recovery folder", server.entry(recovery.id))
        stale.forEach {
            assertNotNull(
                "Buffer cleanup deleted a recovered recording",
                server.entry(it.id)
            )
        }
    }

    /**
     * A rescue too large for one pass ends with every file in one folder, announced once (#288).
     *
     * The ages matter: the newest file is only an hour past the 72h limit and the files left for
     * the last pass span well under an hour, so judged on their own those would be deleted.
     */
    @Test
    fun aRescueOverSeveralPassesKeepsEveryFileInOneFolderAndIsAnnouncedOnce(): Unit = runBlocking {
        authorize()
        val stagingId = requireNotNull(driveCloudStorage.ensureFolderStructure()).stagingId
        server.servePagesOf(25)
        val newest = System.currentTimeMillis() - hours(73)
        val stale = List(60) { index ->
            server.seedFile("stale-$index.m4a", stagingId, newest - index * 2 * 60_000L)
        }
        assertNull(appPreferences.pendingRecoveryFolder.first())

        appPreferences.setCloudUploadMode(CloudUploadMode.ALWAYS_ON)
        cloudSyncManager.startSync()

        val title = appContext.getString(R.string.recovery_notification_title)
        NotificationTaps.awaitPosted(title)
        assertTrue(
            "The first pass moved everything, so this is not a rescue over several passes",
            server.childrenOf(stagingId).isNotEmpty()
        )
        // A second post would only replace this one, so it is cleared to make a second one show.
        appContext.getSystemService(NotificationManager::class.java).cancelAll()
        awaitUntil("The first notice was never cleared") { !isPosted(title) }

        awaitUntil("Staging was never emptied", LOOP_TIMEOUT_MS) {
            server.childrenOf(stagingId).isEmpty()
        }
        awaitUntil("The finished rescue was left pending") {
            appPreferences.pendingRecoveryFolder.first() == null
        }
        awaitDriveQuiet()

        val recovery = server.entries().single {
            it.mimeType == FakeDriveServer.FOLDER_MIME_TYPE &&
                it.name.startsWith(RECOVERY_FOLDER_PREFIX)
        }
        assertEquals(
            "Every rescued file must be in the recovery folder",
            stale.map { it.name }.toSet(),
            server.childrenOf(recovery.id).map { it.name }.toSet()
        )
        assertFalse("The rescue was announced a second time", isPosted(title))
    }

    /**
     * Drive answers 401 once a token is no longer good. The manager must force-refresh and retry
     * rather than replay the rejected token for the rest of its 45-minute cache window — which
     * would stop sync silently while the UI still reported the account as connected.
     */
    @Test
    fun aRejectedTokenIsRefreshedAndTheRequestRetried() = runBlocking {
        authorize()
        assertNotNull(
            "Could not resolve the Drive folder structure",
            driveCloudStorage.ensureFolderStructure()
        )

        val rejected = authorizationClient.currentToken()
        server.revokeToken(rejected)

        // Succeeds only if the 401 was answered with a fresh token and the request replayed.
        val listed = driveCloudStorage.listStagingFiles()
        assertEquals("The retried listing should see an empty staging folder", 0, listed.size)

        val calls = server.recordedCalls()
        assertTrue(
            "No request was ever rejected, so nothing exercised the refresh path",
            calls.any { it.status == 401 && it.bearerToken == rejected }
        )
        val refreshed = authorizationClient.currentToken()
        assertTrue("The manager reused the rejected token", refreshed != rejected)
        assertTrue(
            "No request succeeded with the refreshed token",
            calls.any { it.status == 200 && it.bearerToken == refreshed }
        )
        assertTrue("The grant should still be live", driveAuthManager.isAuthorized.value)

        // The issue asks for the upload to complete, not merely for the refresh to happen: an
        // upload is a resumable two-request exchange, so a refresh that works for a plain GET
        // does not by itself prove one works here.
        val file = File(appContext.cacheDir, "refreshed-upload.m4a").apply {
            writeBytes(ByteArray(2048) { it.toByte() })
        }
        try {
            val uploadedId = driveCloudStorage.uploadSegment(file)
            assertNotNull("The upload after the refresh did not complete", uploadedId)
            val staging = requireFolder(parentId = null, name = ROOT_FOLDER).let { root ->
                requireFolder(parentId = root.id, name = STAGING_FOLDER)
            }
            assertEquals(
                "The refreshed upload did not land in staging",
                listOf(staging.id),
                server.entry(uploadedId!!)!!.parents.toList()
            )
        } finally {
            file.delete()
        }
    }

    /**
     * `grantGeneration` changes whenever the grant does, and anything caching account-scoped Drive
     * state must compare it rather than trust callers to invalidate. Reconnecting to a different
     * account must therefore resolve that account's own folders: reusing the first account's ids
     * would write a user's recordings into an id the new Drive has never heard of.
     */
    @Test
    fun folderIdsAreNotReusedAfterTheGrantChangesAccount() = runBlocking {
        authorize()
        val first = driveCloudStorage.ensureFolderStructure()
        assertNotNull("Could not resolve the first account's folders", first)
        val firstGeneration = driveAuthManager.grantGeneration

        val firstEmail = appPreferences.driveAccountEmail.first()
        assertNotNull("The first account should have been pinned", firstEmail)
        driveAuthManager.signOut()
        server.switchAccount("fake-account-2", "second@example.com")
        authorize()

        assertEquals(
            "Disconnecting should have revoked the first account's grant",
            listOf(firstEmail),
            authorizationClient.revokedAccounts()
        )

        assertTrue(
            "grantGeneration did not change across a disconnect and reconnect",
            driveAuthManager.grantGeneration != firstGeneration
        )
        assertEquals(
            "The new account should have been pinned",
            "fake-account-2",
            appPreferences.driveAccountId.first()
        )

        val second = driveCloudStorage.ensureFolderStructure()
        assertNotNull("Could not resolve the second account's folders", second)
        assertTrue(
            "The second account reused the first account's root folder id",
            second!!.rootId != first!!.rootId
        )
        assertTrue(
            "The second account reused the first account's staging folder id",
            second.stagingId != first.stagingId
        )

        // The ids handed back must be real in the account now connected, and the old ones gone.
        assertNotNull("The new staging id does not exist on the new account", server.entry(second.stagingId))
        assertNull("The old staging id should not exist on the new account", server.entry(first.stagingId))
        assertEquals(
            "The new staging folder must still sit under $ROOT_FOLDER",
            listOf(second.rootId),
            server.entry(second.stagingId)!!.parents.toList()
        )
    }

    /**
     * A saved recording lands in `BackRecorder/` itself and **not** in `staging` (#84).
     *
     * This is the one property of that feature no unit test can establish: the folder ids are
     * resolved by the real [DriveCloudStorage] against a real Drive API, and "root" and "staging"
     * are only distinguishable once both folders actually exist on the server. Getting it wrong
     * is silent at the moment of the save and destroys the file a day later, when buffer cleanup
     * evicts everything in `staging` — so the assertion that matters most is the negative one.
     */
    @Test
    fun aSavedRecordingUploadsIntoTheDriveRootAndNotIntoStaging() = runBlocking {
        authorize()
        appPreferences.setCloudUploadMode(CloudUploadMode.ALWAYS_ON)
        // Resolved up front so `staging` exists: a root-vs-staging assertion proves nothing
        // against a server where staging was never created.
        val folders = requireNotNull(driveCloudStorage.ensureFolderStructure())

        val saved = File(appContext.cacheDir, "Saved Recording.m4a").apply {
            writeBytes(ByteArray(64) { it.toByte() })
        }
        savedRecordingUploader.enqueue(saved, "Saved Recording.m4a")

        // The same long budget the other Drive-upload waits in this class use: this path waits on
        // the billing resolve and then a real Drive round trip, and a hosted emulator is slow
        // enough that the default 30s would flake — which on this repo blocks every PR.
        awaitUntil("The saved recording never reached the fake Drive", LOOP_TIMEOUT_MS) {
            server.entries().any { it.name == "Saved Recording.m4a" }
        }

        val uploaded = server.entries().single { it.name == "Saved Recording.m4a" }
        assertEquals(
            "A saved recording must go in $ROOT_FOLDER itself",
            listOf(folders.rootId),
            uploaded.parents.toList()
        )
        assertFalse(
            "A saved recording in $STAGING_FOLDER is deleted by buffer cleanup a day later",
            folders.stagingId in uploaded.parents
        )
        assertTrue(
            "The uploaded bytes do not match the saved recording",
            uploaded.content.contentEquals(ByteArray(64) { it.toByte() })
        )
    }

    /**
     * A retry after Drive accepted the bytes but lost the response leaves **one** copy, not two
     * (#92).
     *
     * No unit test can establish this: what it turns on is the real [DriveCloudStorage] asking a
     * real Drive API for the `appProperties` run id, against a server that genuinely holds the
     * file the dropped attempt stored. Drive does not dedupe by name, so before the fix the retry
     * added a second copy of the recording to the user's quota.
     */
    @Test
    fun aRetryAfterADroppedResponseDoesNotLeaveASecondCopy() = runBlocking {
        authorize()
        appPreferences.setCloudUploadMode(CloudUploadMode.ALWAYS_ON)
        val folders = requireNotNull(driveCloudStorage.ensureFolderStructure())

        server.failAfterNextUpload()
        val saved = File(appContext.cacheDir, "Dropped Response.m4a").apply {
            writeBytes(ByteArray(96) { it.toByte() })
        }
        savedRecordingUploader.enqueue(saved, "Dropped Response.m4a")

        // Waiting for the file to appear would prove nothing: the dropped attempt stores it
        // immediately, and the retry is two seconds of backoff away - longer than awaitDriveQuiet's
        // one-second window, so the assertion would run before attempt 2 and pass either way. Wait
        // for the retry's own footprint instead: either the dedupe probe, or the second copy a
        // blind retry would have added.
        awaitUntil("The upload was never retried", LOOP_TIMEOUT_MS) {
            server.recordedCalls().any { it.query["q"]?.contains("uploadRunId") == true } ||
                server.entries().count { it.name == "Dropped Response.m4a" } > 1
        }
        awaitDriveQuiet()

        val copies = server.entries().filter { it.name == "Dropped Response.m4a" }
        assertEquals(
            "A retried upload must not add a second copy: $copies",
            1,
            copies.size
        )
        assertEquals(
            "The one copy must still be in $ROOT_FOLDER",
            listOf(folders.rootId),
            copies.single().parents.toList()
        )
    }

    /**
     * The other half of #92, and the one that costs more when it breaks: a copy already in
     * `BackRecorder/` under the same name and the same bytes must **not** be read as this run's,
     * or the recording the user just saved loses its backup silently.
     *
     * The first attempt is refused **before** Drive stores anything, so this run has nothing of
     * its own on Drive when the retry probes. That is what separates a probe asking "is there a
     * file like this?" - which would match the seeded copy and stop - from one asking "is there
     * the file *I* uploaded?". Only the real client against a real listing exercises the
     * `appProperties` query; a unit test can assert what the query says, not what it selects.
     */
    @Test
    fun aPreExistingCopyOfTheSameNameDoesNotSuppressTheBackup() = runBlocking {
        authorize()
        appPreferences.setCloudUploadMode(CloudUploadMode.ALWAYS_ON)
        val folders = requireNotNull(driveCloudStorage.ensureFolderStructure())

        val bytes = ByteArray(96) { it.toByte() }
        val seeded = server.seedFile(
            name = "Reused Name.m4a",
            parentId = folders.rootId,
            content = bytes,
            createdTime = System.currentTimeMillis() - hours(1)
        )

        server.failNextUploadBeforeStoring()
        val saved = File(appContext.cacheDir, "Reused Name.m4a").apply { writeBytes(bytes) }
        savedRecordingUploader.enqueue(saved, "Reused Name.m4a")

        awaitUntil("This run's own copy never reached the fake Drive", LOOP_TIMEOUT_MS) {
            server.entries().any { it.name == "Reused Name.m4a" && it.id != seeded.id }
        }
        awaitDriveQuiet()

        assertEquals(
            "The seeded copy must not be mistaken for this run's",
            2,
            server.entries().count { it.name == "Reused Name.m4a" }
        )
    }

    /**
     * A Drive that is silent when a save's upload starts costs one attempt, not the backup
     * (#199). Only the real client turns a silent socket into the exception the uploader keys on.
     */
    @Test
    fun aSavedRecordingStillUploadsAfterDriveWasSilentAtFirst() = runBlocking {
        authorize()
        appPreferences.setCloudUploadMode(CloudUploadMode.ALWAYS_ON)

        server.ignoreNextReachabilityCheck()
        val saved = File(appContext.cacheDir, "Silent Drive.m4a").apply {
            writeBytes(ByteArray(64) { it.toByte() })
        }
        savedRecordingUploader.enqueue(saved, "Silent Drive.m4a")

        awaitUntil("The saved recording never reached the fake Drive", LOOP_TIMEOUT_MS) {
            server.entries().any { it.name == "Silent Drive.m4a" }
        }
        awaitDriveQuiet()

        assertEquals(1, server.entries().count { it.name == "Silent Drive.m4a" })
        assertEquals(
            "Silence must cost the attempt, and only an answered check may lead to a transfer",
            listOf(FakeDriveServer.UNANSWERED, 200),
            server.recordedCalls()
                .filter { it.path.trimEnd('/').endsWith("/about") && it.query["fields"] == "kind" }
                .map { it.status }
        )
    }

    // ------------------------------------------------------------------ helpers

    private suspend fun authorize() {
        authorizationClient.grantAccess()
        val outcome = driveAuthManager.authorize()
        assertEquals(
            "The fake grant should authorize without consent UI",
            DriveAuthManager.AuthorizationOutcome.Authorized,
            outcome
        )
    }

    /**
     * Records one real segment through [RecordingService] and the recorder fake, and returns the
     * finalized MP4. The activity is launched first because Android forbids starting a microphone
     * foreground service from the background.
     *
     * The segment is completed with a **flush**, not by stopping: `RecordingService` only
     * finalizes a segment when it rotates, so a recording that is merely stopped leaves its last
     * segment open and therefore never pending upload (jacoelt/backrecorder#51). Flushing is the
     * production path that completes a segment — it is what `SaveRecordingUseCase` does — so this
     * is also the shape of the flow a user's upload really travels.
     */
    private suspend fun recordOneSegment(): File {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        RecordingService.start(appContext)
        awaitRecordingService(running = true)

        recorderFactory.awaitRecorder(index = 0).feed(FED_DURATION_MS)

        // No waiting before the flush: a request made before the service's flush collector is
        // ready is queued rather than dropped (#47), and segment filenames carry the segment's
        // id, so a rotation inside the second the segment started cannot truncate its file (#46).
        val flushed = withTimeoutOrNull(STATE_TIMEOUT_MS) { RecordingService.flushCurrentSegment() }
        checkNotNull(flushed) { "flushCurrentSegment() never completed" }

        val file = recorderFactory.awaitFinalizedFiles(count = 1).single()
        awaitUntil("The recorded segment never became pending upload") {
            segmentDao.getNewestPendingUpload(emptySet())?.filePath == file.absolutePath
        }

        stopRecordingAndSettle(recorderFactory)
        return file
    }

    private suspend fun insertPendingSegment(id: String, startTime: Long) {
        val file = File(appContext.cacheDir, "segments/$id.m4a").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(64) { it.toByte() })
        }
        segmentDao.insert(
            SegmentEntity(
                id = id,
                filePath = file.absolutePath,
                waveformPath = "",
                startTime = startTime,
                endTime = startTime + 60_000L,
                durationMs = 60_000L,
                isComplete = true
            )
        )
    }

    /** In the order Drive received them. */
    private fun uploadedSegmentNames(): List<String> =
        server.entries().map { it.name }.filter { it.endsWith(".m4a") }

    private fun recoveryFolder(): FakeDriveServer.Entry? = server.entries()
        .firstOrNull {
            it.mimeType == FakeDriveServer.FOLDER_MIME_TYPE &&
                it.name.startsWith(RECOVERY_FOLDER_PREFIX)
        }

    private fun isPosted(title: String): Boolean =
        appContext.getSystemService(NotificationManager::class.java).activeNotifications.any {
            it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title
        }

    private fun requireFolder(parentId: String?, name: String): FakeDriveServer.Entry {
        val match = server.entries().singleOrNull {
            it.mimeType == FakeDriveServer.FOLDER_MIME_TYPE &&
                it.name == name &&
                (parentId == null || parentId in it.parents)
        }
        return requireNotNull(match) { "No folder named '$name' was created" }
    }

    private fun hours(count: Long): Long = count * 60 * 60 * 1000L

    /**
     * Waits until the fake server has been idle for a continuous window.
     *
     * A single idle sample proves nothing: one sync tick makes several blocking Drive calls in a
     * row and is idle in the gaps between them, so sampling there would let teardown close the
     * server and clear the database underneath the next call.
     */
    private suspend fun awaitDriveQuiet() {
        var consecutive = 0
        awaitUntil("A Drive request was still in flight") {
            consecutive = if (server.isIdle()) consecutive + 1 else 0
            consecutive >= QUIET_POLLS
        }
    }

    private companion object {
        const val ROOT_FOLDER = "BackRecorder"
        const val STAGING_FOLDER = "staging"
        const val RECOVERY_FOLDER_PREFIX = "recovery_"

        /** `recovery_` plus the `yyyy-MM-dd_HH-mm` stamp CloudSyncManager formats. */
        val RECOVERY_FOLDER_NAME = Regex("""recovery_\d{4}-\d{2}-\d{2}_\d{2}-\d{2}""")

        const val FED_DURATION_MS = 1_000L

        /**
         * Awaits that depend on CloudSyncManager's loop get their own, much longer budget.
         * SYNC_INTERVAL_MS is 30s and one failed tick backs off to 60s, so a 30s deadline would
         * fail the test on the first skipped or unlucky tick rather than on the behaviour.
         */
        const val LOOP_TIMEOUT_MS = 150_000L

        /** Consecutive idle polls — about a second at the shared poll interval — that count as quiet. */
        const val QUIET_POLLS = 20
    }
}

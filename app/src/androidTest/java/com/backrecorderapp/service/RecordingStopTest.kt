package com.backrecorderapp.service

import android.Manifest
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.backrecorderapp.MainActivity
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.segment.MediaExtractorDurationProbe
import com.backrecorderapp.service.recorder.FakeAudioRecorderFactory
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.awaitRecordersSettled
import com.backrecorderapp.testing.awaitRecordingService
import com.backrecorderapp.testing.awaitUntil
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.clearRecordedState
import com.backrecorderapp.testing.createNotificationChannels
import com.backrecorderapp.testing.stopRecordingAndSettle
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import javax.inject.Inject

/**
 * What the notification's **Stop** action leaves behind (#63).
 *
 * `RecordingTeardownTest` covers the stops the service decides on for itself; this covers the one
 * the user asks for, which is the only path that writes to DataStore on its way out.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class RecordingStopTest {

    @Inject lateinit var recorderFactory: FakeAudioRecorderFactory
    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var segmentDao: SegmentDao

    private var scenario: ActivityScenario<MainActivity>? = null
    private val preferences = PreferenceSnapshot()

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    /** `startForeground` with the microphone service type needs this even with no mic involved. */
    @get:Rule(order = 1)
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS
    )

    @get:Rule(order = 2)
    val cleanUpAfterwards = cleanUpRule(hiltRule) {
        try {
            runBlocking {
                RecordingService.stop(appContext)
                awaitRecordingService(running = false)
                awaitRecordersSettled(recorderFactory)
            }
        } finally {
            scenario?.close()
            scenario = null
            recorderFactory.reset()
            clearRecordedState(segmentDao)
            runBlocking { preferences.restoreAll() }
        }
    }

    @get:Rule(order = 3)
    val injectAndSeed = object : ExternalResource() {
        override fun before() {
            recorderFactory.reset()
            clearRecordedState(segmentDao)
            createNotificationChannels()
            runBlocking {
                preferences.capture(
                    appPreferences.disclaimerAccepted,
                    appPreferences::setDisclaimerAccepted
                )
                preferences.capture(
                    appPreferences.wasRecordingBeforeShutdown,
                    appPreferences::setWasRecordingBeforeShutdown
                )
                appPreferences.setDisclaimerAccepted(false)
                // What `MainViewModel.toggleRecording` leaves set for the length of a session.
                appPreferences.setWasRecordingBeforeShutdown(true)
            }
        }
    }

    /**
     * Tapping **Stop** must leave the crash-recovery flag clear, or the user ends a recording,
     * reboots, and `BootReceiver` reads a stale `true` and starts recording again (#63).
     *
     * **What this proves, and what it does not.** It fails if the clear is dropped or moved onto a
     * path that does not run, and it is the only coverage of the `ACTION_STOP` branch at all. It
     * does *not* reproduce the cancellation race the issue describes — the write used to be
     * launched on `serviceScope` while `stopSelf()` was called in the same breath, leaving
     * `onDestroy` free to cancel it. `stopSelf()` only posts the teardown to the main thread, so
     * on an idle emulator the launched write wins that race anyway and the old code passes this
     * test; forcing the loss needs a slow DataStore or a starved dispatcher, and attempts at both
     * (occupying every `Dispatchers.Default` worker) failed to flip it reliably. Sequencing the
     * stop behind the write removes the race by construction instead, which is what the self-stop
     * path added in #48 already does.
     *
     * A segment is allowed to open first: a service torn down within milliseconds of
     * `startForegroundService` is killed by the framework before any assertion runs.
     */
    @Test
    fun theNotificationsStopActionClearsTheCrashRecoveryFlag() = runBlocking {
        scenario = ActivityScenario.launch(MainActivity::class.java)

        RecordingService.start(appContext)
        awaitRecordingService(running = true)
        recorderFactory.awaitRecorder(index = 0).feed(FED_DURATION_MS)

        appContext.startService(
            Intent(appContext, RecordingService::class.java).apply {
                action = RecordingService.ACTION_STOP
            }
        )
        awaitRecordingService(running = false)

        // Read once the service has gone, with nothing left running that could still write it:
        // the fix is precisely that the write lands *before* the stop, so no polling is needed.
        assertFalse(
            "Stop left the crash-recovery flag set; a reboot would restart the recording (#63)",
            appPreferences.wasRecordingBeforeShutdown.first()
        )
    }

    /**
     * The segment that is still recording when the service stops has to be closed by somebody.
     * No stop path used to do it, so its row stayed `isComplete = 0` with `endTime` and
     * `durationMs` zero — a row the prune skips, because it only deletes complete rows, and one that
     * `getSegmentsInRange` matches on every later save until `cleanUpSegments` reaches it (#62, #195).
     *
     * Fails without the fix: the row is still incomplete once the service has gone.
     */
    @Test
    fun stoppingFinalizesTheSegmentThatWasStillRecording() = runBlocking {
        scenario = ActivityScenario.launch(MainActivity::class.java)

        RecordingService.start(appContext)
        awaitRecordingService(running = true)
        recorderFactory.awaitRecorder(index = 0).feed(FED_DURATION_MS)

        stopRecordingAndSettle(recorderFactory)

        // The close runs on a scope that outlives the service, so it lands shortly *after* the
        // stop is observable rather than before it — polled, not read once.
        awaitUntil("The segment open at the stop was never closed (#62)") {
            segmentDao.getAllSegments().first().singleOrNull()?.isComplete == true
        }

        val row = segmentDao.getAllSegments().first().single()
        assertTrue("The finalized segment has no duration", row.durationMs > 0)
        assertTrue("The segment's waveform was never written", File(row.waveformPath).exists())
        assertTrue("The segment's audio was discarded", File(row.filePath).length() > 0)
    }

    /**
     * The defect's actual shape: *one* orphan row and its two files per recording session, for the
     * life of the install. Two sessions back to back must leave two complete rows and nothing else.
     *
     * Fails without the fix — two incomplete rows instead.
     */
    @Test
    fun backToBackSessionsAccumulateNoOrphanRows() = runBlocking {
        scenario = ActivityScenario.launch(MainActivity::class.java)

        repeat(SESSIONS) { session ->
            RecordingService.start(appContext)
            awaitRecordingService(running = true)
            recorderFactory.awaitRecorder(index = session).feed(FED_DURATION_MS)
            stopRecordingAndSettle(recorderFactory)
        }

        awaitUntil("Each stopped session left an orphan row behind (#62)") {
            val rows = segmentDao.getAllSegments().first()
            rows.size == SESSIONS && rows.all { it.isComplete }
        }
    }

    /**
     * #195: rows left open by an earlier session are tidied before the next one records. A row
     * whose file was stopped cleanly keeps its audio and is finalized from the file's duration; a
     * row whose file holds nothing readable (a process kill's leftover) goes, files and all. Both
     * are seeded hours old, older than any live session: age is never the test. The repairable one
     * stays inside the 24h buffer, or the prune that follows the repair would take it away.
     *
     * Fails without the fix: both orphans are still incomplete once the next session has started.
     */
    @Test
    fun startingARecordingRepairsOrDiscardsOrphanRows() = runBlocking {
        scenario = ActivityScenario.launch(MainActivity::class.java)

        RecordingService.start(appContext)
        awaitRecordingService(running = true)
        recorderFactory.awaitRecorder(index = 0).feed(FED_DURATION_MS)
        stopRecordingAndSettle(recorderFactory)
        awaitUntil("The first session's segment was never closed") {
            segmentDao.getAllSegments().first().singleOrNull()?.isComplete == true
        }

        val hoursAgo = System.currentTimeMillis() - ORPHAN_AGE_MS
        val readable = segmentDao.getAllSegments().first().single().copy(
            startTime = hoursAgo,
            endTime = 0L,
            durationMs = 0L,
            isComplete = false
        )
        segmentDao.update(readable)
        // A process kill leaves a file with no MOOV atom: the muxer writes it only at stop. Cutting
        // a finished file short is not enough, since a streamable MP4 can carry MOOV right after
        // `ftyp`, so this keeps only the real file's `ftyp` box and follows it with an empty `mdat`.
        val finished = File(readable.filePath).readBytes()
        val ftypSize = ByteBuffer.wrap(finished, 0, 4).int
        val mdatPayload = 4_096
        val truncatedAudio = File(appContext.cacheDir, "segments/truncated.m4a").apply {
            writeBytes(
                finished.copyOf(ftypSize) +
                    ByteBuffer.allocate(8).putInt(8 + mdatPayload).put("mdat".toByteArray()).array() +
                    ByteArray(mdatPayload)
            )
        }
        assertNull(
            "The seeded orphan must be unreadable for this test to mean anything",
            MediaExtractorDurationProbe().durationMs(truncatedAudio)
        )
        val truncatedWaveform = File(appContext.cacheDir, "waveforms/truncated.bin").apply { createNewFile() }
        val truncated = SegmentEntity(
            id = "truncated-orphan",
            filePath = truncatedAudio.absolutePath,
            waveformPath = truncatedWaveform.absolutePath,
            startTime = hoursAgo + 1,
            endTime = 0L,
            durationMs = 0L,
            isComplete = false
        )
        segmentDao.insert(truncated)

        RecordingService.start(appContext)
        awaitRecordingService(running = true)
        recorderFactory.awaitRecorder(index = 1)

        awaitUntil("The orphan rows were not tidied when recording started (#195)") {
            val rows = segmentDao.getAllSegments().first()
            rows.none { it.id == truncated.id } &&
                rows.firstOrNull { it.id == readable.id }?.isComplete == true
        }

        val repaired = segmentDao.getById(readable.id)!!
        assertTrue(
            "The repaired segment's duration ${repaired.durationMs} ms is not the audio it holds",
            repaired.durationMs in (FED_DURATION_MS / 2)..(FED_DURATION_MS * 2)
        )
        assertEquals(repaired.startTime + repaired.durationMs, repaired.endTime)
        assertTrue("The repaired segment's audio was deleted", File(repaired.filePath).length() > 0)
        assertFalse("The unreadable orphan's audio was left behind", truncatedAudio.exists())
        assertFalse("The unreadable orphan's waveform was left behind", truncatedWaveform.exists())

        val live = segmentDao.getAllSegments().first().filterNot { it.id == readable.id }
        assertEquals("The live segment was touched by the cleanup", 1, live.size)
        assertFalse(live.single().isComplete)
    }

    private companion object {
        const val ORPHAN_AGE_MS = 2L * 60 * 60 * 1000
        const val FED_DURATION_MS = 1_000L
        const val SESSIONS = 2
    }
}

package com.backrecorderapp.ui

import android.Manifest
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.db.AppDatabase
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.segment.SegmentManager
import com.backrecorderapp.data.waveform.WaveformRepository
import com.backrecorderapp.service.RecordingService
import com.backrecorderapp.service.recorder.FakeAudioRecorderFactory
import com.backrecorderapp.testing.BlockedFile
import com.backrecorderapp.testing.POLL_INTERVAL_MS
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.STATE_TIMEOUT_MS
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.awaitUntil
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.clearRecordedState
import com.backrecorderapp.testing.createNotificationChannels
import com.backrecorderapp.testing.stopRecordingAndSettle
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import java.io.File
import javax.inject.Inject

/**
 * Recording over a buffer that already holds its 24 hours, with the main screen open: every
 * rotation deletes the oldest audio while the screen may still be reading its waveforms (#262).
 *
 * A crash needs no assertion here: the compose rule fails the test for any exception the app's
 * coroutines left uncaught.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class FullBufferRecordingTest {

    @Inject lateinit var recorderFactory: FakeAudioRecorderFactory
    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var database: AppDatabase
    @Inject lateinit var segmentDao: SegmentDao
    @Inject lateinit var segmentManager: SegmentManager
    @Inject lateinit var waveformRepository: WaveformRepository

    private val preferences = PreferenceSnapshot()

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS
    )

    @get:Rule(order = 2)
    val cleanUpAfterwards = cleanUpRule(hiltRule) {
        try {
            runBlocking { stopRecordingAndSettle(recorderFactory) }
        } finally {
            recorderFactory.reset()
            // Clearing row by row would take a transaction for each of the 2,000.
            runBlocking {
                database.withTransaction { segmentDao.getCompleteSegments().forEach { segmentDao.delete(it) } }
            }
            clearRecordedState(segmentDao)
            runBlocking { preferences.restoreAll() }
        }
    }

    @get:Rule(order = 3)
    val returningUserState = object : ExternalResource() {
        override fun before() {
            recorderFactory.reset()
            clearRecordedState(segmentDao)
            createNotificationChannels()
            runBlocking {
                preferences.capture(appPreferences.disclaimerAccepted, appPreferences::setDisclaimerAccepted)
                appPreferences.setDisclaimerAccepted(true)
                preferences.capture(appPreferences.privacyChoicesMade, appPreferences::setPrivacyChoicesMade)
                appPreferences.setPrivacyChoicesMade(true)
            }
        }
    }

    @get:Rule(order = 4)
    val composeRule = createEmptyComposeRule()

    @Test
    fun recordingOverAFullBufferDeletesTheOldestAudioAndNeverCrashesTheScreen() {
        val seeded = seedFullBuffer()
        val oldest = BlockedFile(File(seeded.first().waveformPath))
        val newest = BlockedFile(File(seeded.last().waveformPath))
        var recordingSince = 0L
        val waveform = File(seeded[1].waveformPath).readBytes()

        oldest.use {
            newest.use {
                oldest.releaseAfter(HOLD_LIMIT_MS, waveform)
                newest.releaseAfter(HOLD_LIMIT_MS, waveform)
                ActivityScenario.launch(MainActivity::class.java).use {
                    // Oldest first: the screen now has every file listed and has read none.
                    awaitOnScreen("the buffer to be read") { oldest.isBeingRead() }
                    awaitOnScreen("the start button") { isShown(string(R.string.start_recording)) }
                    composeRule.onNodeWithText(string(R.string.start_recording)).performClick()
                    awaitOnScreen("the recording to start") { isShown(RECORDING) }
                    recorderFactory.awaitRecorder(index = 0)
                    recordingSince = System.currentTimeMillis()

                    var kept = keptOf(seeded)
                    assertTrue("Starting to record left the excess audio in place", kept.size < seeded.size)
                    repeat(ROTATIONS) { rotation ->
                        rotate()
                        val keptNow = keptOf(seeded)
                        assertTrue("Rotation ${rotation + 1} deleted nothing", keptNow.size < kept.size)
                        kept = keptNow
                    }
                    assertFalse("The files were read before the deletions", oldest.isReleased)

                    // The screen goes on to files that are gone; reaching the newest means it
                    // has been through all of them.
                    oldest.release(waveform)
                    awaitOnScreen("the screen to read past the deleted files") { newest.isBeingRead() }
                    assertFalse("The screen never got past the deleted files", newest.isReleased)
                    newest.release(waveform)
                    rotate()
                    assertStillRecording()
                }
            }
        }

        repeat(REOPENINGS) {
            ActivityScenario.launch(MainActivity::class.java).use {
                awaitOnScreen("the reopened screen") { isShown(string(R.string.select_time_range)) }
                rotate()
                assertStillRecording()
            }
        }

        val rotations = ROTATIONS + 1 + REOPENINGS
        assertTrue(
            "Only ${recorderFactory.startedCount()} segments were recorded over $rotations rotations",
            recorderFactory.startedCount() > rotations
        )
        // Stopped first, and clear of the service's own timer: a rotation would delete under these
        // checks, and one cut short by the stop would leave its deletions half done.
        runBlocking {
            val clearOfTimer = TIMER_MARGIN_MS..SegmentManager.SEGMENT_DURATION_MS - TIMER_MARGIN_MS
            while ((System.currentTimeMillis() - recordingSince) % SegmentManager.SEGMENT_DURATION_MS !in clearOfTimer) {
                delay(POLL_INTERVAL_MS)
            }
            stopRecordingAndSettle(recorderFactory)
            // The recorder settles before its row is closed.
            awaitUntil("The last segment was never closed") { segmentDao.getIncompleteSegments().isEmpty() }
        }
        assertOnlyTheNewestDayIsLeft(seeded)
    }

    private fun assertOnlyTheNewestDayIsLeft(seeded: List<SegmentEntity>) {
        val kept = keptOf(seeded)
        assertEquals("Not the newest audio was kept", seeded.takeLast(kept.size), kept)
        // The segment closed by the stop came after the last deletion, so it is not counted.
        val complete = runBlocking { segmentDao.getCompleteSegments() }
        val keptMs = complete.dropLast(1).sumOf { it.durationMs }
        val newestDeletedMs = seeded[seeded.size - kept.size - 1].durationMs
        assertTrue("More than 24 hours were kept: $keptMs ms", keptMs <= SegmentManager.BUFFER_DURATION_MS)
        assertTrue(
            "Audio that still fitted in the 24 hours was deleted: $keptMs ms kept",
            keptMs + newestDeletedMs > SegmentManager.BUFFER_DURATION_MS
        )
        assertEquals(
            "Files left behind by deleted segments",
            emptyList<String>(),
            seeded.dropLast(kept.size).flatMap { it.files() }.filter { it.exists() }.map { it.name }
        )
        assertEquals(
            "Files missing from kept segments",
            emptyList<String>(),
            kept.flatMap { it.files() }.filterNot { it.exists() }.map { it.name }
        )
        assertEquals(
            "The new recording lost segments",
            recorderFactory.startedCount(),
            complete.size - kept.size
        )
    }

    /**
     * Exactly the buffer's 24 hours, then [EXCESS_SEGMENTS] too many. The oldest are short, so the
     * second each rotation records is enough to push at least one of them out.
     */
    private fun seedFullBuffer(): List<SegmentEntity> {
        val durations = List(EXCESS_SEGMENTS + SHORT_SEGMENTS) { SHORT_SEGMENT_MS } +
            List(FULL_MINUTES) { SegmentManager.SEGMENT_DURATION_MS }
        var start = System.currentTimeMillis() - 1_000L - durations.sum()
        val segments = durations.map { duration ->
            val prepared = segmentManager.prepareSegment(start)
            prepared.audioFile.writeBytes(ByteArray(16))
            waveformRepository.saveAmplitudes(prepared.waveformFile, List(5) { 0.5f })
            SegmentEntity(
                id = prepared.id,
                filePath = prepared.audioFile.absolutePath,
                waveformPath = prepared.waveformFile.absolutePath,
                startTime = start,
                endTime = start + duration,
                durationMs = duration,
                isComplete = true
            ).also { start += duration }
        }
        // One transaction: 2,000 separate ones take longer than the rest of the test.
        runBlocking { database.withTransaction { segments.forEach { segmentDao.insert(it) } } }
        return segments
    }

    private fun keptOf(seeded: List<SegmentEntity>): List<SegmentEntity> {
        val ids = seeded.mapTo(HashSet()) { it.id }
        return runBlocking { segmentDao.getCompleteSegments() }.filter { it.id in ids }
    }

    private fun SegmentEntity.files() = listOf(File(filePath), File(waveformPath))

    private fun rotate() = runBlocking {
        delay(ROTATION_INTERVAL_MS)
        withTimeoutOrNull(STATE_TIMEOUT_MS) { RecordingService.flushCurrentSegment() }
            ?: throw AssertionError("The rotation never completed")
    }

    private fun assertStillRecording() {
        composeRule.waitForIdle()
        assertTrue("The service stopped recording", RecordingService.isRunning.value)
        assertTrue("The screen no longer says it is recording", isShown(RECORDING))
        assertFalse("The screen says it is not recording", isShown(FirstLaunchScreens.NOT_RECORDING))
    }

    private fun awaitOnScreen(what: String, condition: () -> Boolean) =
        composeRule.waitUntil(what, TIMEOUT_MS) { condition() }

    private fun isShown(text: String): Boolean =
        composeRule.onAllNodesWithText(text).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun string(id: Int): String = appContext.getString(id)

    private companion object {
        const val RECORDING = "Recording"
        const val SHORT_SEGMENT_MS = 500L

        /** Five minutes of them: more than the test can record, even if the service's own timer rotates too. */
        const val SHORT_SEGMENTS = 600
        const val FULL_MINUTES = 24 * 60 - 5
        const val EXCESS_SEGMENTS = 5
        const val ROTATIONS = 10
        const val ROTATION_INTERVAL_MS = 1_000L
        const val TIMER_MARGIN_MS = 5_000L
        const val REOPENINGS = 3
        const val TIMEOUT_MS = 30_000L
        const val HOLD_LIMIT_MS = 120_000L
    }
}

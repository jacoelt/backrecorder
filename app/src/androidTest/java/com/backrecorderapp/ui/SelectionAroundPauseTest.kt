package com.backrecorderapp.ui

import android.Manifest
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.service.RecordingService
import com.backrecorderapp.service.recorder.FakeAudioRecorderFactory
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.clearRecordedState
import com.backrecorderapp.testing.createNotificationChannels
import com.backrecorderapp.testing.stopRecordingAndSettle
import com.backrecorderapp.ui.components.WAVEFORM_CANVAS_TEST_TAG
import com.backrecorderapp.util.TimeUtils
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import javax.inject.Inject

/**
 * Real handle drags on a buffer of two sessions with a pause between them (#264, #203), stopped
 * except where a test starts recording. The seeded rows have no files behind them: an unreadable
 * waveform draws as silence, and nothing here saves.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class SelectionAroundPauseTest {

    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var segmentDao: SegmentDao
    @Inject lateinit var recorderFactory: FakeAudioRecorderFactory

    private val preferences = PreferenceSnapshot()

    /** A minute boundary, so the minute the handles snap to is known. */
    private val firstStart =
        (System.currentTimeMillis() / MINUTE_MS) * MINUTE_MS - FIRST_MS - PAUSE_MS - SECOND_MS - MINUTE_MS
    private val secondStart = firstStart + FIRST_MS + PAUSE_MS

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
            clearRecordedState(segmentDao)
            runBlocking { preferences.restoreAll() }
        }
    }

    @get:Rule(order = 3)
    val seedTwoSessions = object : ExternalResource() {
        override fun before() {
            recorderFactory.reset()
            clearRecordedState(segmentDao)
            createNotificationChannels()
            runBlocking {
                preferences.capture(appPreferences.disclaimerAccepted, appPreferences::setDisclaimerAccepted)
                appPreferences.setDisclaimerAccepted(true)
                preferences.capture(appPreferences.privacyChoicesMade, appPreferences::setPrivacyChoicesMade)
                appPreferences.setPrivacyChoicesMade(true)
                segmentDao.insert(segment("first", firstStart, FIRST_MS))
                segmentDao.insert(segment("second", secondStart, SECOND_MS))
            }
        }
    }

    @get:Rule(order = 4)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun handlesOnEachSideOfAPauseKeepAMinuteOfAudioBetweenThem() {
        selectAll()

        // Into the 20 s the first session has after its last whole minute, then as close to it as
        // the end handle goes: onto the pause marker.
        dragHandle(isStart = true, from = { 0f }, to = { gap -> xInFirst(FIRST_MS - 10_000, gap) })
        dragHandle(isStart = false, from = { width.toFloat() }, to = { gap -> pauseMarkerX(gap) })

        awaitSelection(recordedMs = MINUTE_MS, spanMs = PAUSE_MS + MINUTE_MS)
    }

    @Test
    fun theEndHandleMovesInwardsFromTheWholeBufferBeforeTheStartHasMoved() {
        selectAll()

        // The middle of the second session's sixth minute, which snaps up to its end.
        dragHandle(
            isStart = false,
            from = { width.toFloat() },
            to = { gap -> xInFirst(FIRST_MS + 5 * MINUTE_MS + MINUTE_MS / 2, gap) + gap }
        )

        awaitSelection(
            recordedMs = FIRST_MS + 6 * MINUTE_MS,
            spanMs = FIRST_MS + PAUSE_MS + 6 * MINUTE_MS
        )
    }

    @Test
    fun theStartHandleDroppedOnThePauseKeepsAMinuteWhenTheSessionAfterItIsShorter() {
        val shortMs = 20_000L
        runBlocking { segmentDao.insert(segment("second", secondStart, shortMs)) }
        selectAll(secondMs = shortMs)

        dragHandle(isStart = true, from = { 0f }, to = { gap -> pauseMarkerX(gap, secondMs = shortMs) })

        awaitSelection(recordedMs = MINUTE_MS, spanMs = PAUSE_MS + MINUTE_MS)
    }

    @Test
    fun theStartHandleDroppedOnThePauseSelectsOnlyTheSessionAfterIt() {
        selectAll()
        awaitText(string(R.string.selection_before_pause))

        dragHandle(isStart = true, from = { 0f }, to = { gap -> pauseMarkerX(gap) })

        awaitSelectionWithinOneSession(SECOND_MS)
        awaitHandleTime(secondStart)
    }

    @Test
    fun theEndHandleDroppedOnThePauseSelectsOnlyTheSessionBeforeIt() {
        selectAll()
        awaitText(string(R.string.selection_before_pause))

        dragHandle(isStart = false, from = { width.toFloat() }, to = { gap -> pauseMarkerX(gap) })

        awaitSelectionWithinOneSession(FIRST_MS)
        awaitHandleTime(firstStart + FIRST_MS)
    }

    /**
     * Recording starts only once the screen is up: the drag has to land in the live session's first
     * minute. Checks the follow and its label only: the next live tick widens any following
     * selection to a minute, so the minimum the drag itself keeps is pinned in
     * `MainViewModelGapTest`.
     */
    @Test
    fun theStartHandleDraggedToTheLiveEdgeJustAfterAPauseFollowsAcrossIt() {
        awaitText(string(R.string.preset_all))
        RecordingService.start(appContext)
        recorderFactory.awaitRecorder(index = 0)
        composeRule.waitUntil("the live edge to be drawn", TIMEOUT_MS) {
            isShown(TimeUtils.formatTime(System.currentTimeMillis()))
        }
        val liveStart = runBlocking { segmentDao.getIncompleteSegments().single().startTime }
        composeRule.onNodeWithText(string(R.string.preset_all)).performClick()
        composeRule.onNodeWithTag(WAVEFORM_CANVAS_TEST_TAG).performScrollTo()

        dragHandle(isStart = true, from = { 0f }, to = { width.toFloat() })

        val pauseMs = liveStart - (secondStart + SECOND_MS)
        awaitText(
            string(
                R.string.waveform_selection_following_live_across_gap,
                TimeUtils.durationString(MINUTE_MS),
                TimeUtils.compactDuration(pauseMs + MINUTE_MS)
            )
        )
    }

    private fun selectAll(secondMs: Long = SECOND_MS) {
        awaitText(string(R.string.preset_all))
        composeRule.onNodeWithText(string(R.string.preset_all)).performClick()
        awaitSelection(FIRST_MS + secondMs, FIRST_MS + PAUSE_MS + secondMs)
        composeRule.onNodeWithTag(WAVEFORM_CANVAS_TEST_TAG).performScrollTo()
    }

    private fun awaitSelection(recordedMs: Long, spanMs: Long) = awaitText(
        string(
            R.string.waveform_selection_across_gap,
            TimeUtils.durationString(recordedMs),
            TimeUtils.compactDuration(spanMs)
        )
    )

    private fun awaitSelectionWithinOneSession(recordedMs: Long) {
        awaitText(string(R.string.waveform_selection_length, TimeUtils.durationString(recordedMs)))
        composeRule.onNodeWithText(string(R.string.selection_before_pause)).assertDoesNotExist()
    }

    /** As a substring: a selection that reaches into another day shows the day beside the time. */
    private fun awaitHandleTime(time: Long) {
        val clock = TimeUtils.formatTime(time)
        composeRule.waitUntil("a handle at $clock", TIMEOUT_MS) { isShown(clock, substring = true) }
    }

    private fun awaitText(text: String) {
        composeRule.waitUntil("'$text' to appear", TIMEOUT_MS) { isShown(text) }
    }

    private fun isShown(text: String, substring: Boolean = false): Boolean =
        composeRule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()

    private fun string(id: Int, vararg args: Any): String = composeRule.activity.getString(id, *args)

    /** Where [recordedMs] of audio from the buffer's start is drawn, the pause marker not counted. */
    private fun TouchInjectionScope.xInFirst(recordedMs: Long, gap: Float, secondMs: Long = SECOND_MS): Float =
        (width - gap) * recordedMs / (FIRST_MS + secondMs)

    private fun TouchInjectionScope.pauseMarkerX(gap: Float, secondMs: Long = SECOND_MS): Float =
        xInFirst(FIRST_MS, gap, secondMs) + gap / 2

    private fun dragHandle(
        isStart: Boolean,
        from: TouchInjectionScope.() -> Float,
        to: TouchInjectionScope.(gap: Float) -> Float
    ) {
        composeRule.onNodeWithTag(WAVEFORM_CANVAS_TEST_TAG).performTouchInput {
            val tabCentre = TAB_CENTRE_DP.dp.toPx()
            val y = if (isStart) tabCentre else height - tabCentre
            val fromX = from().coerceIn(1f, width - 1f)
            val toX = to(GAP_MARKER_DP.dp.toPx())
            down(Offset(fromX, y))
            moveTo(Offset((fromX + toX) / 2f, y))
            moveTo(Offset(toX, y))
            up()
        }
        composeRule.waitForIdle()
    }

    private fun segment(id: String, startTime: Long, durationMs: Long) = SegmentEntity(
        id = id,
        filePath = "$id.m4a",
        waveformPath = "$id.bin",
        startTime = startTime,
        endTime = startTime + durationMs,
        durationMs = durationMs,
        isComplete = true
    )

    private companion object {
        const val MINUTE_MS = 60_000L
        const val FIRST_MS = 10 * MINUTE_MS + 20_000
        const val PAUSE_MS = 30 * MINUTE_MS + 40_000
        const val SECOND_MS = 10 * MINUTE_MS
        const val TIMEOUT_MS = 30_000L

        /** `WaveformView`'s marker width, and its label row plus half a handle zone. */
        const val GAP_MARKER_DP = 16
        const val TAB_CENTRE_DP = 36
    }
}

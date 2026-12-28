package com.backrecorderapp.ui

import android.Manifest
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.service.recorder.FakeAudioRecorderFactory
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.clearRecordedState
import com.backrecorderapp.testing.createNotificationChannels
import com.backrecorderapp.testing.stopRecordingAndSettle
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import javax.inject.Inject

/**
 * The "Keep recording in the background" card (#161) is offered by the first recording and, once
 * dismissed, never again.
 *
 * The tip's own preference is not seeded: `AppPreferences` has no way back to "never raised", so
 * the test relies on the orchestrator's cleared package data and checks that it starts hidden.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class KeepAliveTipCardTest {

    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var segmentDao: SegmentDao
    @Inject lateinit var recorderFactory: FakeAudioRecorderFactory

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
            clearRecordedState(segmentDao)
            runBlocking { preferences.restoreAll() }
        }
    }

    @get:Rule(order = 3)
    val returningUserState = object : ExternalResource() {
        override fun before() {
            createNotificationChannels()
            runBlocking {
                preferences.capture(
                    appPreferences.disclaimerAccepted,
                    appPreferences::setDisclaimerAccepted
                )
                appPreferences.setDisclaimerAccepted(true)
                preferences.capture(
                    appPreferences.privacyChoicesMade,
                    appPreferences::setPrivacyChoicesMade
                )
                appPreferences.setPrivacyChoicesMade(true)
            }
        }
    }

    @get:Rule(order = 4)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun theFirstRecordingOffersTheCardAndDismissingItIsFinal() {
        FirstLaunchScreens.awaitIdleMainScreen(composeRule)
        composeRule.onNodeWithText(cardTitle()).assertDoesNotExist()

        FirstLaunchScreens.startRecording(composeRule)
        composeRule.waitUntil(timeoutMillis = FirstLaunchScreens.AWAIT_TIMEOUT_MS) { cardIsShown() }

        composeRule.onNodeWithText(composeRule.activity.getString(R.string.dismiss))
            .performScrollTo()
            .performClick()
        composeRule.waitUntil(timeoutMillis = FirstLaunchScreens.AWAIT_TIMEOUT_MS) { !cardIsShown() }

        recorderFactory.awaitRecorder(index = 0)
        FirstLaunchScreens.stopRecording(composeRule)
        FirstLaunchScreens.startRecording(composeRule)
        recorderFactory.awaitRecorder(index = 1)

        awaitPreferenceWritesOfTheStart()
        assertFalse(runBlocking { appPreferences.keepAliveTipVisible.first() })
        composeRule.onNodeWithText(cardTitle()).assertDoesNotExist()
    }

    /**
     * The start raises the tip after the service is already running, so the card's absence means
     * nothing until that write is through. DataStore runs edits in order: once this one, which
     * repeats a value the start has just written, returns, so has the start's.
     */
    private fun awaitPreferenceWritesOfTheStart() = runBlocking {
        appPreferences.setWasRecordingBeforeShutdown(true)
    }

    private fun cardIsShown() =
        composeRule.onAllNodesWithText(cardTitle()).fetchSemanticsNodes().isNotEmpty()

    private fun cardTitle() = composeRule.activity.getString(R.string.keep_alive_tip_title)
}

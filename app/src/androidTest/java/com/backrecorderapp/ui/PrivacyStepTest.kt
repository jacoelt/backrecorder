package com.backrecorderapp.ui

import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.cleanUpRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import javax.inject.Inject

/**
 * The privacy step keeps its switch across a rotation and "Continue" saves it exactly as shown;
 * "Allow diagnostics & continue" (#152) saves it on even when the switch was left off.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class PrivacyStepTest {

    @Inject lateinit var appPreferences: AppPreferences

    private val preferences = PreferenceSnapshot()

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val cleanUpAfterwards = cleanUpRule(hiltRule) {
        runBlocking { preferences.restoreAll() }
    }

    @get:Rule(order = 2)
    val privacyStepPending = object : ExternalResource() {
        override fun before() = runBlocking {
            preferences.capture(
                appPreferences.disclaimerAccepted,
                appPreferences::setDisclaimerAccepted
            )
            appPreferences.setDisclaimerAccepted(true)
            preferences.capture(
                appPreferences.privacyChoicesMade,
                appPreferences::setPrivacyChoicesMade
            )
            appPreferences.setPrivacyChoicesMade(false)
        }
    }

    @get:Rule(order = 3)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun continueAfterTurningDiagnosticsOnAndRotatingSavesItAsOn() {
        FirstLaunchScreens.awaitPrivacyStep(composeRule)
        diagnosticsSwitch().assertIsOff()

        diagnosticsSwitch().performClick()
        composeRule.activityRule.scenario.recreate()

        FirstLaunchScreens.awaitPrivacyStep(composeRule)
        diagnosticsSwitch().assertIsOn()

        FirstLaunchScreens.continueWithDefaultPrivacyChoices(composeRule)
        FirstLaunchScreens.awaitMainScreen(composeRule)

        runBlocking {
            assertTrue(appPreferences.privacyChoicesMade.first())
            assertTrue(appPreferences.diagnosticsConsent.first())
        }
    }

    @Test
    fun allowWithTheSwitchOffSavesDiagnosticsOn() {
        FirstLaunchScreens.awaitPrivacyStep(composeRule)
        diagnosticsSwitch().assertIsOff()

        FirstLaunchScreens.allowDiagnosticsAndContinue(composeRule)
        FirstLaunchScreens.awaitMainScreen(composeRule)

        runBlocking {
            assertTrue(appPreferences.privacyChoicesMade.first())
            assertTrue(appPreferences.diagnosticsConsent.first())
        }
    }

    /** A late read of the preferences file must not move a user already on a screen (#213). */
    @Test
    fun anAnswerReadLateDoesNotReplaceTheScreenOnShow() {
        FirstLaunchScreens.awaitPrivacyStep(composeRule)

        runBlocking {
            appPreferences.setPrivacyChoicesMade(true)
            assertTrue(appPreferences.privacyChoicesMade.first())
        }
        composeRule.waitForIdle()

        FirstLaunchScreens.awaitPrivacyStep(composeRule)
    }

    @Test
    fun aNotificationTapDoesNotSkipTheStep() {
        FirstLaunchScreens.awaitPrivacyStep(composeRule)

        NotificationTaps.tapAndAwaitDelivery(composeRule)

        FirstLaunchScreens.awaitPrivacyStep(composeRule)
    }

    private fun diagnosticsSwitch() = switchTitled(R.string.privacy_diagnostics)

    private fun switchTitled(title: Int) =
        composeRule.onNode(hasText(composeRule.activity.getString(title)) and isToggleable())
}

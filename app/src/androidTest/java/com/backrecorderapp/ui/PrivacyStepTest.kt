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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import javax.inject.Inject

/**
 * The privacy step's "Allow diagnostics & continue" (#152) keeps a marketing choice the user made,
 * and a rotation in between neither resets the switches nor leaves the buttons dead. "Continue"
 * saves a changed switch as shown, which only the composable's handler decides.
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
    fun allowAfterTurningMarketingOnAndRotatingSavesBothAsOn() {
        FirstLaunchScreens.awaitPrivacyStep(composeRule)
        diagnosticsSwitch().assertIsOff()
        marketingSwitch().assertIsOff()

        marketingSwitch().performClick()
        composeRule.activityRule.scenario.recreate()

        FirstLaunchScreens.awaitPrivacyStep(composeRule)
        diagnosticsSwitch().assertIsOff()
        marketingSwitch().assertIsOn()

        FirstLaunchScreens.allowDiagnosticsAndContinue(composeRule)
        FirstLaunchScreens.awaitMainScreen(composeRule)

        runBlocking {
            assertTrue(appPreferences.privacyChoicesMade.first())
            assertTrue(appPreferences.diagnosticsConsent.first())
            assertTrue(appPreferences.marketingConsent.first())
        }
    }

    @Test
    fun continueSavesTheSwitchesExactlyAsShown() {
        FirstLaunchScreens.awaitPrivacyStep(composeRule)
        marketingSwitch().performClick()

        FirstLaunchScreens.continueWithDefaultPrivacyChoices(composeRule)
        FirstLaunchScreens.awaitMainScreen(composeRule)

        runBlocking {
            assertTrue(appPreferences.privacyChoicesMade.first())
            assertFalse(appPreferences.diagnosticsConsent.first())
            assertTrue(appPreferences.marketingConsent.first())
        }
    }

    private fun diagnosticsSwitch() = switchTitled(R.string.privacy_diagnostics)

    private fun marketingSwitch() = switchTitled(R.string.privacy_marketing)

    private fun switchTitled(title: Int) =
        composeRule.onNode(hasText(composeRule.activity.getString(title)) and isToggleable())
}

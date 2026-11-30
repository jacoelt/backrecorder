package com.backrecorderapp.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.cleanUpRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import javax.inject.Inject

/** The keep-alive guide (#161) is reachable from Settings and returns there on Back. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class KeepAliveGuideEntryTest {

    @Inject lateinit var appPreferences: AppPreferences

    private val preferences = PreferenceSnapshot()

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val cleanUpAfterwards = cleanUpRule(hiltRule) {
        runBlocking { preferences.restoreAll() }
    }

    @get:Rule(order = 2)
    val returningUser = object : ExternalResource() {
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
            appPreferences.setPrivacyChoicesMade(true)
        }
    }

    @get:Rule(order = 3)
    val composeRule = createAndroidComposeRule<MainActivity>()

    private fun string(id: Int) = composeRule.activity.getString(id)

    private fun awaitText(text: String) {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun settingsOpensTheGuideAndBackReturnsToSettings() {
        composeRule.waitUntil(timeoutMillis = 30_000) {
            composeRule.onAllNodesWithContentDescription("Settings")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription("Settings").performClick()
        awaitText(string(R.string.settings_keep_alive_desc))

        composeRule.onNodeWithText(string(R.string.settings_keep_alive_desc))
            .performScrollTo().performClick()

        awaitText(string(R.string.keep_alive_battery_heading))
        composeRule.onNodeWithText(string(R.string.keep_alive_battery_open)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.keep_alive_more_detail))
            .performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithContentDescription(string(R.string.back)).performClick()
        awaitText(string(R.string.settings_cloud_storage))
    }
}

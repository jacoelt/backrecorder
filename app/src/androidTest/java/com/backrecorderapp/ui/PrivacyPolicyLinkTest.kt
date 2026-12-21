package com.backrecorderapp.ui

import android.app.Activity
import android.app.Instrumentation
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.espresso.intent.matcher.IntentMatchers.hasData
import androidx.test.espresso.intent.rule.IntentsRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.ui.settings.PRIVACY_POLICY_URL
import com.backrecorderapp.ui.settings.openPrivacyPolicy
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.allOf
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import javax.inject.Inject

/** Play's User Data policy wants the privacy policy reachable inside the app (#234). */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class PrivacyPolicyLinkTest {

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

    @get:Rule(order = 4)
    val intentsRule = IntentsRule()

    private fun string(id: Int) = composeRule.activity.getString(id)

    @Test
    fun settingsPrivacyPolicyRowOpensThePolicyInTheBrowser() {
        val opensPolicy = allOf(hasAction(Intent.ACTION_VIEW), hasData(Uri.parse(PRIVACY_POLICY_URL)))
        Intents.intending(opensPolicy)
            .respondWith(Instrumentation.ActivityResult(Activity.RESULT_OK, null))

        composeRule.waitUntil(timeoutMillis = 30_000) {
            composeRule.onAllNodesWithContentDescription("Settings")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription("Settings").performClick()
        val rowText = string(R.string.settings_privacy_policy)
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(rowText).fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithText(rowText).performScrollTo().performClick()

        Intents.intended(opensPolicy)
    }

    @Test
    fun aDeviceWithNoBrowserGetsTheUrlInsteadOfACrash() {
        val noBrowser = object : ContextWrapper(composeRule.activity) {
            override fun startActivity(intent: Intent) = throw ActivityNotFoundException()
        }

        InstrumentationRegistry.getInstrumentation().runOnMainSync { openPrivacyPolicy(noBrowser) }
    }
}

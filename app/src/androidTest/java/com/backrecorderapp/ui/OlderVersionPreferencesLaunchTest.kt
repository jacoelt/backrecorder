package com.backrecorderapp.ui

import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.cleanUpRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import java.io.File
import javax.inject.Inject

/**
 * An update keeps the settings an older version stored (#213).
 *
 * The file is a checked-in asset holding the keys and types version 1.11.4 wrote, **never one
 * written by today's [AppPreferences]**: seeding through it would rename a key on both sides at
 * once and hide the settings lost by every existing install. So do not regenerate the asset to
 * make this test pass; a failure means the app needs a migration.
 *
 * It holds: disclaimer accepted, privacy step answered, diagnostics on, uploads always on,
 * keep-alive tip answered, last recording stopped by the user, and a made-up Drive account.
 *
 * As in [UnreadablePreferencesLaunchTest], no preference may be read before the activity launches.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class OlderVersionPreferencesLaunchTest {

    @Inject lateinit var appPreferences: AppPreferences

    private val preferencesFile
        get() = File(appContext.filesDir, "datastore/app_preferences.preferences_pb")

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val cleanUpAfterwards = cleanUpRule(hiltRule) { preferencesFile.delete() }

    @get:Rule(order = 2)
    val olderVersionPreferences = object : ExternalResource() {
        override fun before() {
            preferencesFile.parentFile?.mkdirs()
            InstrumentationRegistry.getInstrumentation().context.assets
                .open("app_preferences_1.11.4.preferences_pb")
                .use { asset -> preferencesFile.outputStream().use { asset.copyTo(it) } }
        }
    }

    @get:Rule(order = 3)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun settingsStoredByAnOlderVersionSurviveTheUpdate() {
        FirstLaunchScreens.awaitMainScreen(composeRule)
        FirstLaunchScreens.assertNoDisclaimer(composeRule)
        composeRule.onNodeWithText(string(R.string.privacy_title)).assertDoesNotExist()

        composeRule.onNodeWithContentDescription("Settings").performClick()
        await(isSelected() and hasParent(hasText(string(R.string.settings_cloud_always))))
        await(isOn() and hasText(string(R.string.privacy_diagnostics)))

        runBlocking {
            assertEquals("1234567890", appPreferences.driveAccountId.first())
            assertEquals("someone@example.com", appPreferences.driveAccountEmail.first())
        }
    }

    private fun await(matcher: SemanticsMatcher) =
        composeRule.waitUntil(timeoutMillis = FirstLaunchScreens.AWAIT_TIMEOUT_MS) {
            composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }

    private fun string(id: Int) = composeRule.activity.getString(id)
}

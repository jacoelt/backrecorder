package com.backrecorderapp.ui

import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.notification.mainActivityPendingIntent
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.awaitUntil
import com.backrecorderapp.testing.cleanUpRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import javax.inject.Inject

/** A notification tap that has to launch the app (#190), which is why no rule launches it here. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class NotificationTapColdStartTest {

    @Inject lateinit var appPreferences: AppPreferences

    private val preferences = PreferenceSnapshot()

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val cleanUpAfterwards = cleanUpRule(hiltRule) {
        try {
            onMainThread { activities().forEach { it.finish() } }
            runBlocking { awaitUntil("The app never closed") { onMainThread { activities() }.isEmpty() } }
        } finally {
            runBlocking { preferences.restoreAll() }
        }
    }

    @get:Rule(order = 2)
    val returningUser = object : ExternalResource() {
        override fun before() = runBlocking {
            preferences.capture(appPreferences.disclaimerAccepted, appPreferences::setDisclaimerAccepted)
            appPreferences.setDisclaimerAccepted(true)
            preferences.capture(appPreferences.privacyChoicesMade, appPreferences::setPrivacyChoicesMade)
            appPreferences.setPrivacyChoicesMade(true)
        }
    }

    @get:Rule(order = 3)
    val composeRule = createEmptyComposeRule()

    /** A recreated activity still holds the tap's intent, which must not close Settings again. */
    @Test
    fun theTapThatLaunchedTheAppIsNotReplayedWhenTheActivityIsRecreated() {
        assertTrue("The app was already open", onMainThread { activities() }.isEmpty())

        NotificationTaps.send(mainActivityPendingIntent(appContext))

        awaitText(R.string.start_recording)
        composeRule.onNodeWithContentDescription("Settings").performClick()
        awaitText(R.string.settings_cloud_storage)
        awaitGone(R.string.disclaimer_reminder)

        val launched = onMainThread { resumedActivity()!!.also { it.recreate() } }
        runBlocking {
            awaitUntil("The activity was never recreated") {
                onMainThread { resumedActivity().let { it != null && it !== launched } }
            }
        }

        awaitText(R.string.settings_cloud_storage)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(string(R.string.settings_cloud_storage)).assertExists()
        composeRule.onNodeWithText(string(R.string.disclaimer_reminder)).assertDoesNotExist()
    }

    private fun awaitText(id: Int) =
        composeRule.waitUntil("\"${string(id)}\" to be shown", FirstLaunchScreens.AWAIT_TIMEOUT_MS) {
            isShown(id)
        }

    private fun awaitGone(id: Int) =
        composeRule.waitUntil("\"${string(id)}\" to be gone", FirstLaunchScreens.AWAIT_TIMEOUT_MS) {
            !isShown(id)
        }

    private fun isShown(id: Int): Boolean = composeRule.onAllNodesWithText(string(id))
        .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun string(id: Int): String = appContext.getString(id)

    private fun resumedActivity(): MainActivity? = activitiesIn(Stage.RESUMED).singleOrNull()

    private fun activities(): List<MainActivity> =
        (Stage.values().toList() - Stage.DESTROYED).flatMap(::activitiesIn)

    private fun activitiesIn(stage: Stage): List<MainActivity> =
        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(stage)
            .filterIsInstance<MainActivity>()

    /** The lifecycle registry may only be read there. */
    private fun <T> onMainThread(block: () -> T): T {
        var result: Result<T>? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
}

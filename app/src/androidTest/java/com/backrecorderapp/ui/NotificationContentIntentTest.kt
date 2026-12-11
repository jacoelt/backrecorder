package com.backrecorderapp.ui

import android.app.Activity
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.backrecorderapp.MainActivity
import com.backrecorderapp.notification.mainActivityPendingIntent
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.awaitUntil
import com.backrecorderapp.testing.cleanUpRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Every notification in this app opens the UI through the same content intent, and tapping one
 * while the app is already running used to start a *second* `MainActivity` on top of the first,
 * with its own NavGraph and view models (#139).
 *
 * The assertion is on activity instances rather than on what is drawn, because the second screen
 * is a pixel-perfect copy of the one underneath it - the only visible symptom is a Back press
 * sliding it off to reveal the first.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class NotificationContentIntentTest {

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val cleanUpAfterwards = cleanUpRule(hiltRule) { }

    @Test
    fun aNotificationTapReusesTheRunningActivity() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.moveToState(Lifecycle.State.RESUMED)
            val launched = liveMainActivities().single()

            // Backgrounded first, so that waiting for a resumed activity is a wait for the intent
            // to be delivered. Sent while it is already resumed, the wait is satisfied by the
            // activity that is on screen before the tap, and the assertions below run against a
            // second instance that has not been created yet.
            scenario.moveToState(Lifecycle.State.CREATED)

            mainActivityPendingIntent(appContext).send()

            runBlocking {
                awaitUntil("MainActivity never came back to the foreground") {
                    resumedMainActivity() != null
                }
            }

            assertEquals(1, liveMainActivities().size)
            assertSame(launched, resumedMainActivity())
        }
    }

    /** Every `MainActivity` the process is holding, destroyed ones aside. */
    private fun liveMainActivities(): List<Activity> =
        (Stage.values().toList() - Stage.DESTROYED).flatMap(::mainActivitiesIn)

    private fun resumedMainActivity(): Activity? = mainActivitiesIn(Stage.RESUMED).singleOrNull()

    private fun mainActivitiesIn(stage: Stage): List<Activity> {
        lateinit var activities: List<Activity>
        // The registry is only safe to read from the main thread.
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            activities = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(stage)
                .filter { it is MainActivity }
        }
        return activities
    }
}

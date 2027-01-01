package com.backrecorderapp.ui

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.os.Build
import com.backrecorderapp.notification.mainActivityPendingIntent
import com.backrecorderapp.testing.STATE_TIMEOUT_MS
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.awaitUntil
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicBoolean

/** Taps on this app's notifications, sent as the system sends them: through their intents. */
internal object NotificationTaps {

    private val notificationManager = appContext.getSystemService(NotificationManager::class.java)

    fun awaitPosted(title: String, timeoutMs: Long = STATE_TIMEOUT_MS): Notification {
        runBlocking {
            awaitUntil("No notification titled \"$title\" was posted", timeoutMs) {
                isPosted(title)
            }
        }
        return checkNotNull(posted(title))
    }

    fun isPosted(title: String): Boolean = posted(title) != null

    /** Returns once the running activity has the intent and the screen has settled after it. */
    fun tapAndAwaitDelivery(
        rule: MainComposeRule,
        intent: PendingIntent = mainActivityPendingIntent(appContext)
    ) {
        val delivered = watchDelivery(rule)

        send(intent)

        runBlocking {
            awaitUntil("The running activity was never given the notification's intent") {
                delivered.get()
            }
        }
        rule.waitForIdle()
    }

    /** Turns true when the running activity is given an intent. */
    fun watchDelivery(rule: MainComposeRule): AtomicBoolean {
        val delivered = AtomicBoolean(false)
        rule.runOnUiThread { rule.activity.addOnNewIntentListener { delivered.set(true) } }
        return delivered
    }

    /** The system lets its own taps open an activity over another app; a sender has to ask. */
    fun send(intent: PendingIntent) {
        val options = ActivityOptions.makeBasic()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            options.setPendingIntentBackgroundActivityStartMode(
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
            )
        }
        intent.send(appContext, 0, null, null, null, null, options.toBundle())
    }

    private fun posted(title: String): Notification? =
        notificationManager.activeNotifications.map { it.notification }
            .firstOrNull { it.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title }
}

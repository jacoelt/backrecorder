package com.backrecorderapp.ui

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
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
        val delivered = AtomicBoolean(false)
        rule.runOnUiThread { rule.activity.addOnNewIntentListener { delivered.set(true) } }

        intent.send()

        runBlocking {
            awaitUntil("The running activity was never given the notification's intent") {
                delivered.get()
            }
        }
        rule.waitForIdle()
    }

    private fun posted(title: String): Notification? =
        notificationManager.activeNotifications.map { it.notification }
            .firstOrNull { it.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title }
}

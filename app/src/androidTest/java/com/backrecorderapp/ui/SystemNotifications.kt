package com.backrecorderapp.ui

import android.app.KeyguardManager
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.awaitUntil
import com.backrecorderapp.testing.POLL_INTERVAL_MS
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern

/** Taps made on the system's own screens, which Compose's semantics tree cannot see. */
internal object SystemNotifications {

    private const val SYSTEM_UI = "com.android.systemui"
    private const val ROW_TIMEOUT_MS = 20_000L
    private const val DELIVERY_TIMEOUT_MS = 5_000L

    /** A tap that lands while the shade or the lock screen is still moving is lost. */
    private const val MAX_TAPS = 4

    /** Taps the notification titled [title], and returns once the running activity has its intent. */
    fun tap(device: UiDevice, rule: MainComposeRule, title: String) {
        val delivered = NotificationTaps.watchDelivery(rule)
        repeat(MAX_TAPS) {
            device.waitForIdle()
            val row = device.wait(Until.findObject(By.text(title).pkg(SYSTEM_UI)), ROW_TIMEOUT_MS)
            try {
                row?.click()
            } catch (_: StaleObjectException) {
                // The row was redrawn between finding and tapping it; the next round finds it again.
            }
            if (becomesTrue(delivered)) return
        }
        throw AssertionError("Tapping \"$title\" on the system's screen never reached the app")
    }

    /** Runs [block] on a lock screen with no PIN, and leaves the device as it was. */
    fun whileLocked(device: UiDevice, block: () -> Unit) {
        val lockScreenDisabled = device.executeShellCommand("locksettings get-disabled").trim()
        try {
            device.executeShellCommand("locksettings set-disabled false")
            device.sleep()
            runBlocking { awaitUntil("The device never locked") { isLocked() } }
            device.wakeUp()
            block()
        } finally {
            device.wakeUp()
            device.executeShellCommand("wm dismiss-keyguard")
            awaitUnlocked()
            device.executeShellCommand("locksettings set-disabled $lockScreenDisabled")
        }
    }

    fun awaitUnlocked() = runBlocking { awaitUntil("The device never unlocked") { !isLocked() } }

    private fun isLocked(): Boolean =
        appContext.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun becomesTrue(flag: AtomicBoolean): Boolean = runBlocking {
        withTimeoutOrNull(DELIVERY_TIMEOUT_MS) {
            while (!flag.get()) delay(POLL_INTERVAL_MS)
            true
        } ?: false
    }
}

/** The system's "save as" screen, whose package differs between AOSP and Google images. */
internal object SavePicker {

    private val WINDOW = By.pkg(Pattern.compile(".*\\.documentsui")).depth(0)
    private const val TIMEOUT_MS = 30_000L

    fun awaitOpen(device: UiDevice): Boolean = device.wait(Until.hasObject(WINDOW), TIMEOUT_MS) == true

    fun awaitClosed(device: UiDevice): Boolean = device.wait(Until.gone(WINDOW), TIMEOUT_MS) == true
}

package com.backrecorderapp.ui

import android.app.KeyguardManager
import android.os.SystemClock
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.backrecorderapp.testing.POLL_INTERVAL_MS
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.awaitUntil
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern

/** Taps made on the system's own screens, which Compose's semantics tree cannot see. */
internal object SystemNotifications {

    private const val SYSTEM_UI = "com.android.systemui"

    /** Well inside the limit `HiltTestRunner` puts on a test, which would skip the unlocking. */
    private const val TAP_TIMEOUT_MS = 45_000L
    private const val IDLE_TIMEOUT_MS = 2_000L
    private const val ROW_TIMEOUT_MS = 10_000L
    private const val DELIVERY_TIMEOUT_MS = 5_000L

    /** Opens the shade and taps the notification titled [title] in it. */
    fun tapInShade(device: UiDevice, rule: MainComposeRule, title: String) = try {
        tap(device, rule, title, reveal = { device.openNotification() })
    } finally {
        device.executeShellCommand("cmd statusbar collapse")
    }

    fun tapOnLockScreen(device: UiDevice, rule: MainComposeRule, title: String) =
        tap(device, rule, title, reveal = { device.wakeUp() })

    /**
     * Returns once the running activity has the notification's intent. Repeated, because a tap that
     * lands while the shade or the lock screen is still moving is lost.
     */
    private fun tap(device: UiDevice, rule: MainComposeRule, title: String, reveal: () -> Unit) {
        val delivered = NotificationTaps.watchDelivery(rule)
        val deadline = SystemClock.elapsedRealtime() + TAP_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            reveal()
            device.waitForIdle(IDLE_TIMEOUT_MS)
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
            try {
                awaitUnlocked()
            } finally {
                // Outlives this test's process, and would lock out the ones after it.
                device.executeShellCommand("locksettings set-disabled $lockScreenDisabled")
            }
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

/**
 * The system's "save as" screen, whose package differs between AOSP and Google images.
 *
 * Waited for through [MainComposeRule], never UI Automator's own wait: a composition opens the
 * picker, and under test a composition only moves while its rule is the one waiting.
 */
internal object SavePicker {

    private val WINDOW = By.pkg(Pattern.compile(".*\\.documentsui")).depth(0)

    fun awaitOpen(device: UiDevice, rule: MainComposeRule) =
        rule.waitUntil("the file picker to open", FirstLaunchScreens.AWAIT_TIMEOUT_MS) {
            device.hasObject(WINDOW)
        }

    fun awaitClosed(device: UiDevice, rule: MainComposeRule) =
        rule.waitUntil("the file picker to close", FirstLaunchScreens.AWAIT_TIMEOUT_MS) {
            !device.hasObject(WINDOW)
        }
}

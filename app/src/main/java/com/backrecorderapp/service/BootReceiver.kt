package com.backrecorderapp.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.notification.notifyRecordingInterruptedByReboot
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * Restarts recording after a reboot when it was running at shutdown, or, where Android withholds
 * the microphone from a service started at boot, tells the user and offers to resume (#244).
 *
 * Dependencies are resolved through [EntryPointAccessors] rather than `@AndroidEntryPoint`, so that
 * a `BOOT_COMPLETED` broadcast arriving while no Hilt component exists is ignored instead of
 * killing the process. That happens under instrumentation: `HiltTestApplication`'s component is
 * built by `HiltAndroidRule`, so between process start and the first test there is nothing to
 * inject from, and a generated `inject()` call at that moment aborts the whole test run.
 */
class BootReceiver : BroadcastReceiver() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface BootReceiverEntryPoint {
        fun appPreferences(): AppPreferences
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val appPreferences = appPreferencesOrNull(context) ?: return

        val wasRecording = runBlocking {
            appPreferences.wasRecordingBeforeShutdown.first()
        }

        when (bootRestartFor(wasRecording, Build.VERSION.SDK_INT)) {
            BootRestart.NONE -> Unit
            BootRestart.RESTART -> RecordingService.start(context)
            BootRestart.OFFER_RESUME -> {
                notifyRecordingInterruptedByReboot(context)
                // The notification now stands for this session. Left set, every later reboot would
                // report this one again; resuming sets it anew through the app's own start.
                runBlocking {
                    runCatching { appPreferences.setWasRecordingBeforeShutdown(false) }
                        .exceptionOrNull()
                        ?.let { Log.e(TAG, "Failed to clear the crash-recovery flag", it) }
                }
            }
        }
    }

    private fun appPreferencesOrNull(context: Context): AppPreferences? {
        // Only the lookup is guarded: a failure to provision AppPreferences itself is a real
        // defect and should crash rather than silently skip the restart.
        val entryPoint = try {
            EntryPointAccessors
                .fromApplication(context.applicationContext, BootReceiverEntryPoint::class.java)
        } catch (e: IllegalStateException) {
            // No Hilt component yet (instrumentation before the first test). Nothing to restart.
            Log.w(TAG, "Boot broadcast arrived with no Hilt component; skipping restart", e)
            return null
        }
        return entryPoint.appPreferences()
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}

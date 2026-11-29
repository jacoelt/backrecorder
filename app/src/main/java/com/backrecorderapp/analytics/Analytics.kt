package com.backrecorderapp.analytics

import android.util.Log
import com.backrecorderapp.data.billing.BillingPeriod
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.CloudUploadMode
import com.backrecorderapp.data.preferences.Milestone
import com.backrecorderapp.di.ApplicationScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What call sites report (#130). Each call returns at once and never throws: an event is never
 * worth delaying or failing the action it describes. The `first` flags are claimed whatever the
 * consent, because they mean the first on this install, not the first one reported.
 */
@Singleton
class Analytics @Inject constructor(
    private val tracker: AnalyticsTracker,
    private val appPreferences: AppPreferences,
    private val networkTypeReader: NetworkTypeReader,
    @ApplicationScope private val scope: CoroutineScope
) {
    private companion object {
        const val TAG = "Analytics"
    }

    /** A start the user asked for, never a `BootReceiver` or crash-recovery restart. */
    fun recordingStarted() = send {
        AnalyticsEvent.RecordingStarted(first = appPreferences.claimMilestone(Milestone.RECORDING_STARTED))
    }

    fun recordingSaved(durationMs: Long) = send {
        AnalyticsEvent.RecordingSaved(
            first = appPreferences.claimMilestone(Milestone.RECORDING_SAVED),
            duration = DurationBucket.of(durationMs),
            network = networkTypeReader.current()
        )
    }

    fun driveConnected() = send {
        AnalyticsEvent.DriveConnected(first = appPreferences.claimMilestone(Milestone.DRIVE_CONNECTED))
    }

    fun uploadModeChanged(mode: CloudUploadMode) = send { AnalyticsEvent.UploadModeChanged(mode) }

    /** Play's purchase sheet is on screen. */
    fun checkoutBegun(plan: BillingPeriod, trial: Boolean) =
        send { AnalyticsEvent.BeginCheckout(plan, trial) }

    private fun send(build: suspend () -> AnalyticsEvent) {
        scope.launch {
            try {
                tracker.log(build())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not report an analytics event", e)
            }
        }
    }
}

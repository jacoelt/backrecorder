package com.backrecorderapp.diagnostics

import android.util.Log
import com.backrecorderapp.data.billing.BillingRepository
import com.backrecorderapp.data.cloud.DriveAuthManager
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.ComplimentaryAccessStore
import com.backrecorderapp.di.ApplicationScope
import com.backrecorderapp.domain.SubscriptionGate
import com.backrecorderapp.service.RecordingService
import com.backrecorderapp.util.retryIndefinitely
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The app state every crash report carries (#129). Each value is coarse on purpose: a state, a
 * flag or a bucket, never anything that could single a user out.
 */
@Singleton
class CrashContextKeys @Inject constructor(
    private val crashReporter: CrashReporter,
    private val billingRepository: BillingRepository,
    private val complimentaryAccessStore: ComplimentaryAccessStore,
    private val subscriptionGate: SubscriptionGate,
    private val appPreferences: AppPreferences,
    private val driveAuthManager: DriveAuthManager,
    private val segmentDao: SegmentDao,
    @ApplicationScope private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "CrashContextKeys"

        private const val IS_RECORDING = "is_recording"
        private const val PREMIUM = "premium"
        private const val STATUS_RESOLVED = "status_resolved"
        private const val UPLOAD_MODE = "upload_mode"
        private const val DRIVE_CONNECTED = "drive_connected"
        private const val SEGMENT_COUNT = "segment_count"

        // Segments are one minute each (SegmentManager.SEGMENT_DURATION_MS), so these edges are
        // roughly 10 min, 1 h, 6 h and the full 24 h buffer.
        fun segmentCountBucket(count: Int): String = when {
            count <= 0 -> "0"
            count <= 10 -> "1-10"
            count <= 60 -> "11-60"
            count <= 360 -> "61-360"
            count <= 1440 -> "361-1440"
            else -> ">1440"
        }
    }

    fun start() {
        follow(IS_RECORDING, RecordingService.isRunning)
        follow(
            PREMIUM,
            combine(
                billingRepository.subscriptionStatus,
                complimentaryAccessStore.granted
            ) { status, complimentary -> SubscriptionGate.isPremium(status, complimentary) }
        )
        follow(STATUS_RESOLVED, subscriptionGate.statusResolved)
        follow(UPLOAD_MODE, appPreferences.cloudUploadMode.map { it.name.lowercase() })
        follow(DRIVE_CONNECTED, driveAuthManager.isAuthorized)
        follow(SEGMENT_COUNT, segmentDao.observeSegmentCount().map(::segmentCountBucket))
    }

    private fun follow(key: String, values: Flow<Any>) {
        scope.launch {
            values
                .map { it.toString() }
                .retryIndefinitely(
                    onPersistentFailure = { Log.w(TAG, "Still cannot read crash key $key", it) }
                )
                .distinctUntilChanged()
                .collect { value ->
                    runCatching { crashReporter.setKey(key, value) }
                        .onFailure { Log.w(TAG, "Could not set crash key $key", it) }
                }
        }
    }
}

package com.backrecorderapp.analytics

import android.util.Log
import com.backrecorderapp.data.billing.BillingRepository
import com.backrecorderapp.data.cloud.DriveAuthManager
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.ComplimentaryAccessStore
import com.backrecorderapp.di.ApplicationScope
import com.backrecorderapp.domain.SubscriptionGate
import com.backrecorderapp.util.retryIndefinitely
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The user properties that segment every event (#130). `upload_mode` follows the stored mode, so
 * the OFF → WIFI_ONLY promotion on connecting Drive (#80) is reported like a tap. `premium` is
 * withheld until entitlement is resolved: the unresolved default reads FREE for everyone, paying
 * subscribers included, and would mis-segment their first events of every launch.
 */
@Singleton
class AnalyticsUserProperties @Inject constructor(
    private val tracker: AnalyticsTracker,
    private val appPreferences: AppPreferences,
    private val billingRepository: BillingRepository,
    private val complimentaryAccessStore: ComplimentaryAccessStore,
    private val subscriptionGate: SubscriptionGate,
    private val driveAuthManager: DriveAuthManager,
    @ApplicationScope private val scope: CoroutineScope
) {
    private companion object {
        const val TAG = "AnalyticsUserProperties"
    }

    fun start() {
        follow(UserProperty.UPLOAD_MODE, appPreferences.cloudUploadMode.map { it.analyticsValue })
        follow(
            UserProperty.PREMIUM,
            combine(
                subscriptionGate.statusResolved,
                billingRepository.subscriptionStatus,
                complimentaryAccessStore.granted
            ) { resolved, status, complimentary ->
                if (resolved) SubscriptionGate.isPremium(status, complimentary).toString() else null
            }.filterNotNull()
        )
        follow(UserProperty.DRIVE_CONNECTED, driveAuthManager.isAuthorized.map { it.toString() })
    }

    private fun follow(property: UserProperty, values: Flow<String>) {
        scope.launch {
            values
                .retryIndefinitely(
                    onPersistentFailure = {
                        Log.w(TAG, "Still cannot read user property ${property.key}", it)
                    }
                )
                .distinctUntilChanged()
                .collect { value ->
                    runCatching { tracker.setUserProperty(property, value) }
                        .onFailure { Log.w(TAG, "Could not set user property ${property.key}", it) }
                }
        }
    }
}

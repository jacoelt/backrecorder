package com.backrecorderapp.analytics

import android.os.Bundle
import android.util.Log
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.analytics.FirebaseAnalytics.ConsentStatus
import com.google.firebase.analytics.FirebaseAnalytics.ConsentType

/**
 * Consent drives Google Consent Mode v2 and collection together, all four types as one choice:
 * the app asks a single *marketing measurement* question, and Google Ads requires the two ad
 * types for EEA and UK traffic. The manifest denies everything until the first read lands.
 *
 * Events are dropped while consent is off rather than handed to the SDK. User properties are
 * always applied: they travel only on events, and dropping them would leave a later opt-in
 * reporting none until each value next changed.
 *
 * Every call is fenced, because callers include the application scope, which has no handler.
 */
class FirebaseAnalyticsTracker(
    private val analytics: FirebaseAnalytics
) : AnalyticsTracker {

    private companion object {
        const val TAG = "FirebaseAnalytics"
    }

    @Volatile
    private var enabled = false

    override fun setCollectionEnabled(enabled: Boolean) = fenced {
        val withdrawn = this.enabled && !enabled
        this.enabled = enabled
        val status = if (enabled) ConsentStatus.GRANTED else ConsentStatus.DENIED
        analytics.setConsent(
            mapOf(
                ConsentType.ANALYTICS_STORAGE to status,
                ConsentType.AD_STORAGE to status,
                ConsentType.AD_USER_DATA to status,
                ConsentType.AD_PERSONALIZATION to status
            )
        )
        analytics.setAnalyticsCollectionEnabled(enabled)
        // Data gathered under the consent just withdrawn may still be waiting to upload.
        if (withdrawn) analytics.resetAnalyticsData()
    }

    override fun log(event: AnalyticsEvent) = fenced {
        if (!enabled) return@fenced
        val params = Bundle().apply { event.params.forEach { (key, value) -> putString(key, value) } }
        analytics.logEvent(event.name, params)
    }

    override fun setUserProperty(property: UserProperty, value: String) = fenced {
        analytics.setUserProperty(property.key, value)
    }

    private inline fun fenced(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "Analytics call failed", e)
        }
    }
}

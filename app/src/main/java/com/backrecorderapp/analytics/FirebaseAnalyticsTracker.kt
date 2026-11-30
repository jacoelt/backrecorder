package com.backrecorderapp.analytics

import android.os.Bundle
import android.util.Log
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.analytics.FirebaseAnalytics.ConsentStatus
import com.google.firebase.analytics.FirebaseAnalytics.ConsentType
import java.util.concurrent.ConcurrentHashMap

/**
 * Consent drives collection and three Consent Mode v2 types as one choice: the app asks a single
 * *marketing measurement* question, and Google Ads requires `ad_storage` and `ad_user_data` for
 * EEA and UK attribution. `ad_personalization` is denied in every state (#155): the app shows no
 * ads and runs no remarketing, and the consent text describes neither. The manifest denies
 * everything until the first read lands.
 *
 * Events are dropped while consent is off rather than handed to the SDK. User properties are
 * cached and re-applied on every enable: their follower sends each value once, the SDK may ignore
 * them while collection is off, and a withdrawal's reset clears them, so an opt-in would
 * otherwise report none until each value next changed.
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

    private val userProperties = ConcurrentHashMap<UserProperty, String>()

    override fun setCollectionEnabled(enabled: Boolean) = fenced {
        val withdrawn = this.enabled && !enabled
        this.enabled = enabled
        val status = if (enabled) ConsentStatus.GRANTED else ConsentStatus.DENIED
        analytics.setConsent(
            mapOf(
                ConsentType.ANALYTICS_STORAGE to status,
                ConsentType.AD_STORAGE to status,
                ConsentType.AD_USER_DATA to status,
                ConsentType.AD_PERSONALIZATION to ConsentStatus.DENIED
            )
        )
        analytics.setAnalyticsCollectionEnabled(enabled)
        // Data gathered under the consent just withdrawn may still be waiting to upload.
        if (withdrawn) analytics.resetAnalyticsData()
        if (enabled) userProperties.forEach { (property, value) -> analytics.setUserProperty(property.key, value) }
    }

    override fun log(event: AnalyticsEvent) = fenced {
        if (!enabled) return@fenced
        val params = Bundle().apply { event.params.forEach { (key, value) -> putString(key, value) } }
        analytics.logEvent(event.name, params)
    }

    override fun setUserProperty(property: UserProperty, value: String) = fenced {
        userProperties[property] = value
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

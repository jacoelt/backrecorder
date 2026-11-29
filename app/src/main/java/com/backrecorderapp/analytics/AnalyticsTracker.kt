package com.backrecorderapp.analytics

/**
 * Install attribution and conversion events (#130), behind a seam shaped like
 * [com.backrecorderapp.diagnostics.CrashReporter]: production binds Firebase Analytics in
 * [com.backrecorderapp.di.AnalyticsModule], a build without `google-services.json` binds
 * [NoOpAnalyticsTracker], and tests use a recording fake. Nothing passed here may identify the
 * user, and there is no user id.
 */
interface AnalyticsTracker {

    /** Follows the stored marketing-measurement consent; off until it is known to be on. */
    fun setCollectionEnabled(enabled: Boolean)

    fun log(event: AnalyticsEvent)

    fun setUserProperty(property: UserProperty, value: String)
}

object NoOpAnalyticsTracker : AnalyticsTracker {
    override fun setCollectionEnabled(enabled: Boolean) = Unit
    override fun log(event: AnalyticsEvent) = Unit
    override fun setUserProperty(property: UserProperty, value: String) = Unit
}

package com.backrecorderapp.analytics

class FakeAnalyticsTracker : AnalyticsTracker {

    val collectionStates = mutableListOf<Boolean>()
    val events = mutableListOf<AnalyticsEvent>()
    val userProperties = mutableListOf<Pair<UserProperty, String>>()

    override fun setCollectionEnabled(enabled: Boolean) {
        collectionStates += enabled
    }

    override fun log(event: AnalyticsEvent) {
        events += event
    }

    override fun setUserProperty(property: UserProperty, value: String) {
        userProperties += property to value
    }
}

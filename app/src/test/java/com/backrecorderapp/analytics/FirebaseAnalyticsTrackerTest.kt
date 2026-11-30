package com.backrecorderapp.analytics

import android.os.Bundle
import android.util.Log
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.analytics.FirebaseAnalytics.ConsentStatus
import com.google.firebase.analytics.FirebaseAnalytics.ConsentType
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.After
import org.junit.Before
import org.junit.Test

class FirebaseAnalyticsTrackerTest {

    private val analytics = mockk<FirebaseAnalytics>(relaxed = true)
    private val tracker = FirebaseAnalyticsTracker(analytics)

    private val choiceDrivenTypes = listOf(
        ConsentType.ANALYTICS_STORAGE,
        ConsentType.AD_STORAGE,
        ConsentType.AD_USER_DATA
    )

    private fun consentFor(status: ConsentStatus) =
        choiceDrivenTypes.associateWith { status } + (ConsentType.AD_PERSONALIZATION to ConsentStatus.DENIED)

    @Before
    fun setup() {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>(), any()) } returns 0
        mockkConstructor(Bundle::class)
        every { anyConstructed<Bundle>().putString(any(), any()) } just Runs
    }

    @After
    fun tearDown() {
        unmockkConstructor(Bundle::class)
        unmockkStatic(Log::class)
    }

    @Test
    fun `nothing is logged before consent`() {
        tracker.log(AnalyticsEvent.RecordingStarted(first = true))

        verify(exactly = 0) { analytics.logEvent(any(), any()) }
    }

    @Test
    fun `consent grants storage and ad user data, never ad personalization, and turns collection on`() {
        tracker.setCollectionEnabled(true)

        verify { analytics.setConsent(consentFor(ConsentStatus.GRANTED)) }
        verify { analytics.setAnalyticsCollectionEnabled(true) }

        tracker.log(AnalyticsEvent.RecordingStarted(first = true))
        verify(exactly = 1) { analytics.logEvent("recording_started", any()) }
    }

    @Test
    fun `denied consent denies every type and keeps the install's data`() {
        tracker.setCollectionEnabled(false)

        verify { analytics.setConsent(consentFor(ConsentStatus.DENIED)) }
        verify { analytics.setAnalyticsCollectionEnabled(false) }
        verify(exactly = 0) { analytics.resetAnalyticsData() }
    }

    @Test
    fun `withdrawing consent stops collection and clears what was gathered under it`() {
        tracker.setCollectionEnabled(true)
        tracker.setCollectionEnabled(false)

        verifyOrder {
            analytics.setAnalyticsCollectionEnabled(false)
            analytics.resetAnalyticsData()
        }
        tracker.log(AnalyticsEvent.DriveConnected(first = true))
        verify(exactly = 0) { analytics.logEvent(any(), any()) }
    }

    @Test
    fun `ad personalization stays denied across every consent transition`() {
        tracker.setCollectionEnabled(true)
        tracker.setCollectionEnabled(false)
        tracker.setCollectionEnabled(true)

        verify(exactly = 3) {
            analytics.setConsent(match { it[ConsentType.AD_PERSONALIZATION] == ConsentStatus.DENIED })
        }
        verify(exactly = 0) {
            analytics.setConsent(match { it[ConsentType.AD_PERSONALIZATION] != ConsentStatus.DENIED })
        }
    }

    @Test
    fun `user properties are applied regardless of consent`() {
        tracker.setUserProperty(UserProperty.UPLOAD_MODE, "wifi_only")

        verify { analytics.setUserProperty("upload_mode", "wifi_only") }
    }

    @Test
    fun `user properties set before an opt-in or wiped by a withdrawal are applied again`() {
        tracker.setUserProperty(UserProperty.UPLOAD_MODE, "wifi_only")
        tracker.setCollectionEnabled(true)
        tracker.setCollectionEnabled(false)
        tracker.setCollectionEnabled(true)

        verifyOrder {
            analytics.setUserProperty("upload_mode", "wifi_only")
            analytics.setAnalyticsCollectionEnabled(true)
            analytics.setUserProperty("upload_mode", "wifi_only")
            analytics.resetAnalyticsData()
            analytics.setAnalyticsCollectionEnabled(true)
            analytics.setUserProperty("upload_mode", "wifi_only")
        }
    }

    @Test
    fun `a throwing SDK does not reach the caller`() {
        every { analytics.setConsent(any()) } throws IllegalStateException()

        tracker.setCollectionEnabled(true)
    }
}

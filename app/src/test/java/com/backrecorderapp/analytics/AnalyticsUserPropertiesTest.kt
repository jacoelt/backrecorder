package com.backrecorderapp.analytics

import com.backrecorderapp.data.billing.BillingRepository
import com.backrecorderapp.data.billing.SubscriptionStatus
import com.backrecorderapp.data.cloud.DriveAuthManager
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.CloudUploadMode
import com.backrecorderapp.data.preferences.ComplimentaryAccessStore
import com.backrecorderapp.domain.SubscriptionGate
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AnalyticsUserPropertiesTest {

    private val tracker = FakeAnalyticsTracker()
    private val uploadMode = MutableStateFlow(CloudUploadMode.OFF)
    private val status = MutableStateFlow(SubscriptionStatus.FREE)
    private val resolved = MutableStateFlow(false)
    private val complimentary = MutableStateFlow(false)
    private val authorized = MutableStateFlow(false)

    @Before
    fun setup() {
        val preferences = mockk<AppPreferences> { every { cloudUploadMode } returns uploadMode }
        val billing = mockk<BillingRepository> { every { subscriptionStatus } returns status }
        val complimentaryStore =
            mockk<ComplimentaryAccessStore> { every { granted } returns complimentary }
        val gate = mockk<SubscriptionGate> { every { statusResolved } returns resolved }
        val drive = mockk<DriveAuthManager> { every { isAuthorized } returns authorized }

        AnalyticsUserProperties(
            tracker,
            preferences,
            billing,
            complimentaryStore,
            gate,
            drive,
            CoroutineScope(UnconfinedTestDispatcher())
        ).start()
    }

    private fun valuesOf(property: UserProperty) =
        tracker.userProperties.filter { it.first == property }.map { it.second }

    @Test
    fun `premium is withheld until entitlement is resolved`() {
        assertEquals(emptyList<String>(), valuesOf(UserProperty.PREMIUM))

        status.value = SubscriptionStatus.ACTIVE
        resolved.value = true

        assertEquals(listOf("true"), valuesOf(UserProperty.PREMIUM))
    }

    @Test
    fun `premium reports a resolved free plan and follows a later change either way`() {
        resolved.value = true
        status.value = SubscriptionStatus.ACTIVE
        status.value = SubscriptionStatus.FREE

        assertEquals(listOf("false", "true", "false"), valuesOf(UserProperty.PREMIUM))
    }

    @Test
    fun `complimentary access counts as premium`() {
        complimentary.value = true
        resolved.value = true

        assertEquals(listOf("true"), valuesOf(UserProperty.PREMIUM))
    }

    @Test
    fun `upload mode follows the stored mode, the promotion on connecting Drive included`() {
        uploadMode.value = CloudUploadMode.WIFI_ONLY

        assertEquals(listOf("off", "wifi_only"), valuesOf(UserProperty.UPLOAD_MODE))
    }

    @Test
    fun `drive connected follows the grant`() {
        authorized.value = true

        assertEquals(listOf("false", "true"), valuesOf(UserProperty.DRIVE_CONNECTED))
    }
}

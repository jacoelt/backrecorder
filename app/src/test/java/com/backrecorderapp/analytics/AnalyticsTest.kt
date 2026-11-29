package com.backrecorderapp.analytics

import android.util.Log
import com.backrecorderapp.data.billing.BillingPeriod
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.CloudUploadMode
import com.backrecorderapp.data.preferences.Milestone
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class AnalyticsTest {

    private val tracker = FakeAnalyticsTracker()
    private val claimed = mutableSetOf<Milestone>()
    private val preferences = mockk<AppPreferences> {
        coEvery { claimMilestone(any()) } answers { claimed.add(firstArg()) }
    }
    private val networkTypeReader = mockk<NetworkTypeReader> {
        every { current() } returns NetworkType.CELLULAR
    }
    private val analytics =
        Analytics(tracker, preferences, networkTypeReader, CoroutineScope(UnconfinedTestDispatcher()))

    @Before
    fun setup() {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>(), any()) } returns 0
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    @Test
    fun `only the first recording of the install is flagged first`() {
        analytics.recordingStarted()
        analytics.recordingStarted()

        assertEquals(
            listOf(
                AnalyticsEvent.RecordingStarted(first = true),
                AnalyticsEvent.RecordingStarted(first = false)
            ),
            tracker.events
        )
    }

    @Test
    fun `every save is reported with a bucketed duration and the network at save time`() {
        analytics.recordingSaved(durationMs = 45 * 60_000L)
        analytics.recordingSaved(durationMs = 60_000L)

        assertEquals(
            listOf(
                AnalyticsEvent.RecordingSaved(true, DurationBucket.FROM_30_MIN_TO_2_H, NetworkType.CELLULAR),
                AnalyticsEvent.RecordingSaved(false, DurationBucket.UNDER_5_MIN, NetworkType.CELLULAR)
            ),
            tracker.events
        )
    }

    @Test
    fun `each milestone is first independently of the others`() {
        analytics.recordingStarted()
        analytics.driveConnected()
        analytics.driveConnected()

        assertEquals(
            listOf(
                AnalyticsEvent.RecordingStarted(first = true),
                AnalyticsEvent.DriveConnected(first = true),
                AnalyticsEvent.DriveConnected(first = false)
            ),
            tracker.events
        )
    }

    @Test
    fun `settings and checkout events carry their values`() {
        analytics.uploadModeChanged(CloudUploadMode.WIFI_ONLY)
        analytics.checkoutBegun(BillingPeriod.MONTHLY, trial = true)

        assertEquals(mapOf("mode" to "wifi_only"), tracker.events[0].params)
        assertEquals("begin_checkout", tracker.events[1].name)
        assertEquals(mapOf("plan" to "monthly", "trial" to "true"), tracker.events[1].params)
    }

    @Test
    fun `an unreadable preferences file costs the event, never the caller`() {
        coEvery { preferences.claimMilestone(any()) } throws IOException("corrupt")
        val escaped = mutableListOf<Throwable>()
        val scope = CoroutineScope(UnconfinedTestDispatcher() + CoroutineExceptionHandler { _, e -> escaped += e })

        Analytics(tracker, preferences, networkTypeReader, scope).recordingStarted()

        assertTrue(tracker.events.isEmpty())
        assertTrue(escaped.isEmpty())
    }

    @Test
    fun `duration buckets split at five minutes, half an hour and two hours`() {
        val minute = 60_000L
        assertEquals(DurationBucket.UNDER_5_MIN, DurationBucket.of(5 * minute - 1))
        assertEquals(DurationBucket.FROM_5_TO_30_MIN, DurationBucket.of(5 * minute))
        assertEquals(DurationBucket.FROM_30_MIN_TO_2_H, DurationBucket.of(30 * minute))
        assertEquals(DurationBucket.FROM_30_MIN_TO_2_H, DurationBucket.of(120 * minute))
        assertEquals(DurationBucket.OVER_2_H, DurationBucket.of(120 * minute + 1))
    }

    /** Firebase silently drops an event, or a parameter, whose name breaks its rules. */
    @Test
    fun `every name fits Firebase's limits`() {
        val events = listOf(
            AnalyticsEvent.RecordingStarted(true),
            AnalyticsEvent.RecordingSaved(true, DurationBucket.OVER_2_H, NetworkType.WIFI),
            AnalyticsEvent.DriveConnected(true),
            AnalyticsEvent.UploadModeChanged(CloudUploadMode.ALWAYS_ON),
            AnalyticsEvent.BeginCheckout(BillingPeriod.YEARLY, trial = false)
        )
        val name = Regex("[a-zA-Z][a-zA-Z0-9_]*")
        events.forEach { event ->
            assertTrue(event.name, event.name.length <= 40 && name.matches(event.name))
            assertTrue(event.name, event.params.size <= 25)
            event.params.forEach { (key, value) ->
                assertTrue(key, key.length <= 40 && name.matches(key))
                assertTrue(value, value.length <= 100)
            }
        }
        UserProperty.entries.forEach {
            assertTrue(it.key, it.key.length <= 24 && name.matches(it.key))
        }
    }
}

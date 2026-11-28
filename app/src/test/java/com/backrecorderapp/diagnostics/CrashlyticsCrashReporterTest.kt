package com.backrecorderapp.diagnostics

import android.util.Log
import com.google.firebase.crashlytics.FirebaseCrashlytics
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

class CrashlyticsCrashReporterTest {

    private val crashlytics = mockk<FirebaseCrashlytics>(relaxed = true)
    private val reporter = CrashlyticsCrashReporter(crashlytics)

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
    fun `nothing is recorded before consent`() {
        reporter.recordNonFatal(IllegalStateException(), "save_failed")
        reporter.log("something")

        verify(exactly = 0) { crashlytics.recordException(any()) }
        verify(exactly = 0) { crashlytics.log(any()) }
    }

    @Test
    fun `withdrawing consent disables collection and discards unsent reports`() {
        reporter.setCollectionEnabled(true)
        reporter.setCollectionEnabled(false)

        verify { crashlytics.setCrashlyticsCollectionEnabled(false) }
        verify(exactly = 1) { crashlytics.deleteUnsentReports() }

        reporter.recordNonFatal(IllegalStateException(), "save_failed")
        verify(exactly = 0) { crashlytics.recordException(any()) }
    }

    @Test
    fun `with consent a non-fatal is recorded with its message scrubbed`() {
        reporter.setCollectionEnabled(true)
        val recorded = slot<Throwable>()
        every { crashlytics.recordException(capture(recorded)) } returns Unit

        reporter.recordNonFatal(IllegalStateException("cannot write content://docs/42"), "save_failed")

        verify { crashlytics.setCrashlyticsCollectionEnabled(true) }
        assertFalse(recorded.captured.message!!.contains("docs/42"))
    }

    @Test
    fun `a throw from the SDK never reaches the caller`() {
        every { crashlytics.setCrashlyticsCollectionEnabled(any()) } throws IllegalStateException()

        reporter.setCollectionEnabled(true)
    }
}

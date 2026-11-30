package com.backrecorderapp.diagnostics

import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.FileNotFoundException

class ScrubbingUncaughtExceptionHandlerTest {

    private class CapturingHandler : Thread.UncaughtExceptionHandler {
        val received = mutableListOf<Throwable>()
        override fun uncaughtException(t: Thread, e: Throwable) {
            received += e
        }
    }

    private var original: Thread.UncaughtExceptionHandler? = null
    private val crashlytics = CapturingHandler()

    @Before
    fun setUp() {
        original = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(crashlytics)
    }

    @After
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(original)
        unmockkObject(CrashReportSanitizer)
    }

    @Test
    fun `a sanitizer that fails reports only the type and stack, never the raw message`() {
        mockkObject(CrashReportSanitizer)
        every { CrashReportSanitizer.sanitize(any()) } throws StackOverflowError()
        ScrubbingUncaughtExceptionHandler.install()
        val crash = FileNotFoundException("/storage/emulated/0/Meeting with Bob.m4a")

        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), crash)

        val reported = crashlytics.received.single()
        assertTrue(reported is ScrubbedException)
        assertEquals(FileNotFoundException::class.java.name, reported.message)
        assertEquals(crash.stackTrace.toList(), reported.stackTrace.toList())
    }

    @Test
    fun `an uncaught crash naming a recording reaches the wrapped handler scrubbed`() {
        ScrubbingUncaughtExceptionHandler.install()
        val crash = IllegalStateException(
            "save failed",
            FileNotFoundException("/storage/emulated/0/Meeting with Bob.m4a: open failed")
        )
        val handler = Thread.getDefaultUncaughtExceptionHandler()
        assertNotNull(handler)

        handler!!.uncaughtException(Thread.currentThread(), crash)

        val reported = crashlytics.received.single()
        val messages = generateSequence(reported) { it.cause }.mapNotNull { it.message }.toList()
        assertFalse(messages.toString(), messages.any { it.contains("Bob") })
        assertTrue(messages.toString(), messages.any { it.contains(FileNotFoundException::class.java.name) })
        assertEquals(crash.stackTrace.toList(), reported.stackTrace.toList())
    }

    @Test
    fun `a clean crash is passed through as the original so grouping keeps its type`() {
        ScrubbingUncaughtExceptionHandler.install()
        val crash = IllegalStateException("segment rotation failed")

        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), crash)

        assertSame(crash, crashlytics.received.single())
    }

    @Test
    fun `with no default handler there is nothing to wrap`() {
        Thread.setDefaultUncaughtExceptionHandler(null)

        ScrubbingUncaughtExceptionHandler.install()

        assertNull(Thread.getDefaultUncaughtExceptionHandler())
    }

    @Test
    fun `installing twice wraps once`() {
        ScrubbingUncaughtExceptionHandler.install()
        val first = Thread.getDefaultUncaughtExceptionHandler()

        ScrubbingUncaughtExceptionHandler.install()

        assertSame(first, Thread.getDefaultUncaughtExceptionHandler())
        Thread.getDefaultUncaughtExceptionHandler()!!
            .uncaughtException(Thread.currentThread(), IllegalStateException("x"))
        assertEquals(1, crashlytics.received.size)
    }
}

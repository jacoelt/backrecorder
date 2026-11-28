package com.backrecorderapp.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException

class CrashReportSanitizerTest {

    @Test
    fun `scrubs paths, uris and addresses`() {
        assertEquals(
            "<path>: open failed: ENOENT",
            CrashReportSanitizer.scrub(
                "/storage/emulated/0/Music/Meeting with Bob.m4a: open failed: ENOENT"
            )
        )
        assertEquals(
            "write failed for <uri> as <email>",
            CrashReportSanitizer.scrub(
                "write failed for content://com.android.providers/document/123 as someone@example.com"
            )
        )
    }

    @Test
    fun `leaves ordinary messages alone`() {
        assertEquals(
            "Timed out after 10000 ms",
            CrashReportSanitizer.scrub("Timed out after 10000 ms")
        )
    }

    @Test
    fun `a clean exception is reported as itself`() {
        val clean = IllegalStateException("Recorder refused to start")

        assertSame(clean, CrashReportSanitizer.sanitize(clean))
    }

    @Test
    fun `a dirty cause chain is copied with scrubbed messages and original stack traces`() {
        val cause = FileNotFoundException("/storage/emulated/0/Music/Meeting with Bob.m4a")
        val outer = RuntimeException("save failed", cause)

        val sanitized = CrashReportSanitizer.sanitize(outer)

        assertEquals("java.lang.RuntimeException: save failed", sanitized.message)
        assertEquals(outer.stackTrace.toList(), sanitized.stackTrace.toList())
        val sanitizedCause = sanitized.cause!!
        assertEquals("java.io.FileNotFoundException: <path>", sanitizedCause.message)
        assertEquals(cause.stackTrace.toList(), sanitizedCause.stackTrace.toList())
        assertFalse(sanitizedCause.message!!.contains("Bob"))
    }

    @Test
    fun `a self-referencing cause does not loop`() {
        val looping = object : Exception("content://x/y") {
            override val cause: Throwable get() = this
        }

        assertTrue(CrashReportSanitizer.sanitize(looping).message!!.endsWith("<uri>"))
    }
}

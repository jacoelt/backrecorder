package com.backrecorderapp.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException

class CrashReportSanitizerTest {

    @Test
    fun `scrubs SAF document ids and one-segment file names`() {
        val scrubbed = CrashReportSanitizer.scrub(
            "Missing file for primary:My meeting.m4a at /storage/emulated/0/My meeting.m4a"
        )

        assertFalse(scrubbed, scrubbed.contains("meeting"))
        assertFalse(scrubbed, scrubbed.contains("primary:My"))
        assertFalse(CrashReportSanitizer.scrub("open /My meeting.m4a").contains("meeting"))
        assertEquals(
            "queryProductDetails: 2 msg",
            CrashReportSanitizer.scrub("queryProductDetails: 2 msg")
        )
    }

    @Test
    fun `a cause chain deeper than the inspected depth is not passed through whole`() {
        var chain: Throwable = FileNotFoundException("/storage/emulated/0/Meeting with Bob.m4a")
        repeat(9) { chain = RuntimeException("wrapped", chain) }

        val sanitized = CrashReportSanitizer.sanitize(chain)

        val messages = generateSequence(sanitized) { it.cause }.mapNotNull { it.message }.toList()
        assertFalse(messages.toString(), messages.any { it.contains("Bob") })
    }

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

package com.backrecorderapp.build

import java.io.File
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessAdbTest {

    // The one executable sure to exist wherever these tests run.
    private val java = File(System.getProperty("java.home"), "bin").let { bin ->
        File(bin, "java.exe").takeIf(File::exists) ?: File(bin, "java")
    }

    @Test
    fun `a successful command answers its output`() {
        assertTrue(ProcessAdb(java).run("--version").orEmpty().isNotBlank())
    }

    @Test
    fun `a failed command answers null`() {
        assertNull(ProcessAdb(java).run("--no-such-option"))
    }

    @Test
    fun `a missing executable answers null`() {
        assertNull(ProcessAdb(File("no-such-adb")).run("devices"))
    }
}

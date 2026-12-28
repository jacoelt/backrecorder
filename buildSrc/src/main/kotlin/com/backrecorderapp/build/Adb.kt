package com.backrecorderapp.build

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

fun interface Adb {
    /** Standard output, or null when the command failed or did not finish. */
    fun run(vararg arguments: String): String?
}

class ProcessAdb(private val executable: File) : Adb {

    // Output goes to a file, not a pipe: an adb command that starts the adb server leaves it
    // holding the output handle on Windows, and reading a pipe to its end would then never return.
    override fun run(vararg arguments: String): String? {
        val output = File.createTempFile("adb", ".txt")
        return try {
            val process = ProcessBuilder(executable.path, *arguments)
                .redirectOutput(output)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                // The Android plugin ignores this variable, and both must ask the same adb server.
                .apply { environment().remove("ADB_SERVER_SOCKET") }
                .start()
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return null
            }
            output.readText().takeIf { process.exitValue() == 0 }
        } catch (_: IOException) {
            null
        } finally {
            output.delete()
        }
    }

    private companion object {
        const val TIMEOUT_SECONDS = 30L
    }
}

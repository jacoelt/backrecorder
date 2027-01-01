package com.backrecorderapp

import android.app.Application
import android.content.Context
import android.os.Debug
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import dagger.hilt.android.testing.HiltTestApplication
import kotlin.concurrent.thread

/**
 * Swaps [BackRecorderApp] for [HiltTestApplication] in instrumented tests, because the real
 * application's `onCreate` connects billing and resumes cloud sync.
 *
 * Also fails a test process that outlives [HANG_TIMEOUT_ARGUMENT]. The runner's own
 * `timeout_msec` covers only the test method, not the rules around it, which is where the
 * activity is launched and preferences are seeded. Timing the process works because the
 * orchestrator gives each test its own; the argument comes from Gradle, so a bare
 * `am instrument`, which runs the whole suite in one process, is not limited.
 */
class HiltTestRunner : AndroidJUnitRunner() {

    override fun newApplication(
        cl: ClassLoader?,
        className: String?,
        context: Context?
    ): Application = super.newApplication(cl, HiltTestApplication::class.java.name, context)

    override fun onStart() {
        InstrumentationRegistry.getArguments().getString(HANG_TIMEOUT_ARGUMENT)?.toLong()
            ?.let { failWhenHung(seconds = it, testThread = Thread.currentThread()) }
        super.onStart()
    }

    private fun failWhenHung(seconds: Long, testThread: Thread) {
        thread(name = "HangWatchdog", isDaemon = true) {
            Thread.sleep(seconds * 1_000)
            if (Debug.isDebuggerConnected()) return@thread

            val stacks = Thread.getAllStackTraces()
            stacks.forEach { (thread, frames) -> Log.e(TAG, describe(thread, frames)) }
            val hang = HungTestException(
                "Still running after $seconds s.\n" +
                    listOf(Looper.getMainLooper().thread, testThread)
                        .joinToString("\n") { describe(it, stacks[it].orEmpty()) }
            )
            // Reporting goes through the runner, which the hang may have locked up too.
            thread(name = "HangReport", isDaemon = true) { onException(null, hang) }
                .join(REPORT_TIMEOUT_MS)
            Process.killProcess(Process.myPid())
        }
    }

    private fun describe(thread: Thread, frames: Array<out StackTraceElement>) =
        "\"${thread.name}\" ${thread.state}\n" + frames.joinToString("\n") { "    at $it" }

    private class HungTestException(message: String) : RuntimeException(message)

    private companion object {
        const val TAG = "HangWatchdog"
        const val HANG_TIMEOUT_ARGUMENT = "hangTimeoutSeconds"
        const val REPORT_TIMEOUT_MS = 10_000L
    }
}

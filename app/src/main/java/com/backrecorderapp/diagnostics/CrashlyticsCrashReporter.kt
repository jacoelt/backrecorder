package com.backrecorderapp.diagnostics

import android.util.Log
import com.google.firebase.crashlytics.FirebaseCrashlytics

/**
 * Non-fatals and logs are dropped, not queued, while consent is off: Crashlytics keeps what it is
 * given on disk even with collection disabled, and a report written before consent would then be
 * sent by a later opt-in. Keys are kept because they travel only inside a report.
 *
 * Every call is fenced: callers report from catch blocks and from the application scope, which
 * has no exception handler, so a reporter that throws would turn a handled failure into a crash.
 */
class CrashlyticsCrashReporter(
    private val crashlytics: FirebaseCrashlytics
) : CrashReporter {

    private companion object {
        const val TAG = "CrashlyticsReporter"
    }

    @Volatile
    private var enabled = false

    override fun setCollectionEnabled(enabled: Boolean) = fenced {
        this.enabled = enabled
        crashlytics.setCrashlyticsCollectionEnabled(enabled)
        // Crashes caught while consent was off are held as unsent reports; they were never
        // consented to, so a later opt-in must not send them.
        if (!enabled) crashlytics.deleteUnsentReports()
    }

    override fun recordNonFatal(throwable: Throwable, context: String) = fenced {
        if (!enabled) return@fenced
        crashlytics.log("non-fatal: $context")
        crashlytics.recordException(CrashReportSanitizer.sanitize(throwable))
    }

    override fun setKey(name: String, value: String) = fenced {
        crashlytics.setCustomKey(name, value)
    }

    override fun log(message: String) = fenced {
        if (!enabled) return@fenced
        crashlytics.log(CrashReportSanitizer.scrub(message))
    }

    private inline fun fenced(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "Crash reporting call failed", e)
        }
    }
}

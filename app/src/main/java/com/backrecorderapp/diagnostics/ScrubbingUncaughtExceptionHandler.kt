package com.backrecorderapp.diagnostics

/**
 * Scrubs an uncaught crash before the handler it wraps sees it (#147). Crashlytics installs its own
 * default handler synchronously inside `FirebaseCrashlytics` initialisation, so wrapping whatever is
 * the default once that has run puts [CrashReportSanitizer] in front of fatal reports too, not just
 * non-fatals. The platform handler further down the chain gets the scrubbed copy as well, so a
 * release crash's logcat line loses the path but keeps the type name and the original stack.
 */
class ScrubbingUncaughtExceptionHandler(
    private val delegate: Thread.UncaughtExceptionHandler
) : Thread.UncaughtExceptionHandler {

    companion object {
        /** Idempotent, so a second call cannot stack wrappers or scrub twice. */
        fun install() {
            val current = Thread.getDefaultUncaughtExceptionHandler() ?: return
            if (current is ScrubbingUncaughtExceptionHandler) return
            Thread.setDefaultUncaughtExceptionHandler(ScrubbingUncaughtExceptionHandler(current))
        }
    }

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        // A throw out of here would replace the crash being reported with one about the scrubber.
        val reported = runCatching { CrashReportSanitizer.sanitize(throwable) }.getOrDefault(throwable)
        delegate.uncaughtException(thread, reported)
    }
}

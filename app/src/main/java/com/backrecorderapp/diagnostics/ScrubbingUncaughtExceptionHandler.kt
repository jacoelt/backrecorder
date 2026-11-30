package com.backrecorderapp.diagnostics

/**
 * Scrubs an uncaught crash before the handler it wraps sees it (#147). Crashlytics installs its own
 * default handler synchronously inside `FirebaseCrashlytics` initialisation, so wrapping whatever is
 * the default once that has run puts [CrashReportSanitizer] in front of fatal reports too, not just
 * non-fatals. The platform handler further down the chain gets the scrubbed copy as well, so dropbox
 * and Play vitals record such a crash as [ScrubbedException], with the original type in its message
 * and the original stack. Logcat's FATAL line is written earlier, by the platform's pre-handler,
 * and still carries the raw message.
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
        // A throw out of here would replace the crash being reported with one about the scrubber,
        // and falling back to the original would send the message unscrubbed; the type and stack
        // are all that is safe to keep.
        val reported = runCatching { CrashReportSanitizer.sanitize(throwable) }.getOrElse {
            ScrubbedException(throwable.javaClass.name, null).apply { stackTrace = throwable.stackTrace }
        }
        delegate.uncaughtException(thread, reported)
    }
}

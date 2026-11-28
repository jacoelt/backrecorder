package com.backrecorderapp.diagnostics

/**
 * Strips what could identify a user from text bound for a crash report. Exception messages are the
 * risk: a `FileNotFoundException` names the recording's path, a SAF failure carries its URI, a
 * Drive error can quote the account address.
 */
object CrashReportSanitizer {

    private const val MAX_CAUSE_DEPTH = 8

    private val uri = Regex("""\b[a-zA-Z][a-zA-Z0-9+.\-]*://\S+""")
    private val email = Regex("""[\w.+\-]+@[\w\-]+(\.[\w\-]+)+""")
    // Segments may contain spaces, because recording names do; that can swallow the rest of a
    // sentence up to the next colon or quote, and over-scrubbing is the right way to be wrong.
    private val path = Regex("""(?:/[^/\n:'"]+){2,}/?""")

    fun scrub(text: String): String = text
        .replace(uri, "<uri>")
        .replace(email, "<email>")
        .replace(path, "<path>")

    /**
     * [throwable] itself when nothing in its cause chain needs scrubbing, so Crashlytics keeps
     * grouping by the real exception type; otherwise a copy whose messages are scrubbed and whose
     * stack traces are the originals.
     */
    fun sanitize(throwable: Throwable): Throwable =
        if (chain(throwable).all { it.message == null || scrub(it.message!!) == it.message }) {
            throwable
        } else {
            copyScrubbed(throwable, 0)
        }

    private fun chain(throwable: Throwable): List<Throwable> =
        generateSequence(throwable) { it.cause?.takeIf { cause -> cause !== it } }
            .take(MAX_CAUSE_DEPTH)
            .toList()

    private fun copyScrubbed(throwable: Throwable, depth: Int): Throwable {
        val cause = throwable.cause
            ?.takeIf { it !== throwable && depth + 1 < MAX_CAUSE_DEPTH }
            ?.let { copyScrubbed(it, depth + 1) }
        val message = throwable.message?.let { ": ${scrub(it)}" }.orEmpty()
        return ScrubbedException(throwable.javaClass.name + message, cause).apply {
            stackTrace = throwable.stackTrace
        }
    }
}

class ScrubbedException(message: String, cause: Throwable?) : Exception(message, cause)

package com.backrecorderapp.diagnostics

/**
 * Strips what could identify a user from text bound for a crash report. Exception messages are the
 * risk: a `FileNotFoundException` names the recording's path, a SAF failure carries its URI, a
 * Drive error can quote the account address.
 */
object CrashReportSanitizer {

    // Bounds the walk over a cause chain, which can also be cyclic. Real chains are a few levels
    // deep; anything past this is dropped from the scrubbed copy.
    private const val MAX_CAUSE_DEPTH = 8

    private val uri = Regex("""\b[a-zA-Z][a-zA-Z0-9+.\-]*://\S+""")
    private val email = Regex("""[\w.+\-]+@[\w\-]+(\.[\w\-]+)+""")
    // Segments may contain spaces, because recording names do; that can swallow the rest of a
    // sentence up to the next colon or quote, and over-scrubbing is the right way to be wrong.
    // A lone `/My meeting.m4a` is one segment; the extension is what marks it as a file name.
    private val path = Regex("""(?:/[^/\n:'"]+){2,}/?|/[^/\s:'"][^/\n:'"]*\.\w{1,5}\b""")
    // SAF document ids (`primary:Music/My meeting.m4a`) carry the name with no leading slash.
    private val documentId = Regex("""\b[\w\-]+:(?=[^\s/])[^\n:'"]*[/.][^\n:'"]*""")

    fun scrub(text: String): String = text
        .replace(uri, "<uri>")
        .replace(email, "<email>")
        .replace(documentId, "<path>")
        .replace(path, "<path>")

    /**
     * [throwable] itself when nothing in its cause chain needs scrubbing, so Crashlytics keeps
     * grouping by the real exception type; otherwise a copy whose messages are scrubbed and whose
     * stack traces are the originals. A chain longer than the inspected depth is always copied,
     * since the copy is what drops the causes nobody looked at.
     */
    fun sanitize(throwable: Throwable): Throwable {
        val inspected = chain(throwable)
        val clean = inspected.all { it.message == null || scrub(it.message!!) == it.message }
        val truncated = inspected.size == MAX_CAUSE_DEPTH &&
            inspected.last().cause.let { it != null && it !== inspected.last() }
        return if (clean && !truncated) throwable else copyScrubbed(throwable, 0)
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

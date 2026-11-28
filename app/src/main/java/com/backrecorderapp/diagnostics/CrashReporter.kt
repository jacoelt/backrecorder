package com.backrecorderapp.diagnostics

/**
 * Crash and error reporting (#129), behind a seam like the recorder and billing ones: production
 * binds Crashlytics in [com.backrecorderapp.di.DiagnosticsModule], a build without
 * `google-services.json` binds [NoOpCrashReporter], and tests use a recording fake.
 *
 * Nothing passed here may identify the user: no account email, Drive file id, recording name,
 * SAF URI or file path, and never a user id. Implementations scrub messages
 * ([CrashReportSanitizer]) as a backstop, not as permission to pass such things in.
 */
interface CrashReporter {

    /** Follows the stored diagnostics consent; off until it is known to be on. */
    fun setCollectionEnabled(enabled: Boolean)

    /** One call per real failure path, not per log line. [context] names the path. */
    fun recordNonFatal(throwable: Throwable, context: String)

    fun setKey(name: String, value: String)

    fun log(message: String)
}

object NoOpCrashReporter : CrashReporter {
    override fun setCollectionEnabled(enabled: Boolean) = Unit
    override fun recordNonFatal(throwable: Throwable, context: String) = Unit
    override fun setKey(name: String, value: String) = Unit
    override fun log(message: String) = Unit
}

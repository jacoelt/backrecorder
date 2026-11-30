package com.backrecorderapp.di

import android.content.Context
import com.backrecorderapp.diagnostics.CrashReporter
import com.backrecorderapp.diagnostics.CrashlyticsCrashReporter
import com.backrecorderapp.diagnostics.NoOpCrashReporter
import com.backrecorderapp.diagnostics.ScrubbingUncaughtExceptionHandler
import com.google.firebase.FirebaseApp
import com.google.firebase.crashlytics.FirebaseCrashlytics
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Its own module so instrumented tests can replace just this binding with
 * `@TestInstallIn(replaces = [DiagnosticsModule::class])`.
 *
 * Firebase initializes itself from `google-services.json` before `Application.onCreate`; a build
 * without that file (every CI build, any fork) has no default app, and `FirebaseCrashlytics`
 * would throw on first use, so the no-op reporter is bound instead.
 */
@Module
@InstallIn(SingletonComponent::class)
object DiagnosticsModule {

    @Provides
    @Singleton
    fun provideCrashReporter(@ApplicationContext context: Context): CrashReporter =
        if (FirebaseApp.getApps(context).isEmpty()) {
            NoOpCrashReporter
        } else {
            // getInstance() returning means Crashlytics' own handler is installed, so the wrapper
            // goes on top of it rather than under it.
            val crashlytics = FirebaseCrashlytics.getInstance()
            ScrubbingUncaughtExceptionHandler.install()
            CrashlyticsCrashReporter(crashlytics)
        }
}

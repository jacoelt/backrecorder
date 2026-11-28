package com.backrecorderapp.di

import com.backrecorderapp.diagnostics.CrashReporter
import com.backrecorderapp.diagnostics.NoOpCrashReporter
import dagger.Module
import dagger.Provides
import dagger.hilt.components.SingletonComponent
import dagger.hilt.testing.TestInstallIn
import javax.inject.Singleton

/**
 * Replaces [DiagnosticsModule] for every instrumented test, so no test can depend on whether a
 * `google-services.json` happened to be present when the APK was built.
 */
@Module
@TestInstallIn(components = [SingletonComponent::class], replaces = [DiagnosticsModule::class])
object FakeDiagnosticsModule {

    @Provides
    @Singleton
    fun provideCrashReporter(): CrashReporter = NoOpCrashReporter
}

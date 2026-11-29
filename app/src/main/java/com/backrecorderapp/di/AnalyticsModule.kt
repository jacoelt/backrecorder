package com.backrecorderapp.di

import android.content.Context
import com.backrecorderapp.analytics.AnalyticsTracker
import com.backrecorderapp.analytics.FirebaseAnalyticsTracker
import com.backrecorderapp.analytics.NoOpAnalyticsTracker
import com.google.firebase.FirebaseApp
import com.google.firebase.analytics.FirebaseAnalytics
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Its own module so instrumented tests can replace just this binding. No default Firebase app
 * (no `google-services.json`, as on every CI build) binds the no-op tracker, as
 * [DiagnosticsModule] does.
 */
@Module
@InstallIn(SingletonComponent::class)
object AnalyticsModule {

    @Provides
    @Singleton
    fun provideAnalyticsTracker(@ApplicationContext context: Context): AnalyticsTracker =
        if (FirebaseApp.getApps(context).isEmpty()) {
            NoOpAnalyticsTracker
        } else {
            FirebaseAnalyticsTracker(FirebaseAnalytics.getInstance(context))
        }
}

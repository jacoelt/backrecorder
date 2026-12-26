package com.backrecorderapp.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Qualifier
import javax.inject.Singleton

private val Context.appPreferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "app_preferences"
)

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AppPreferencesDataStore

@Module
@InstallIn(SingletonComponent::class)
object AppPreferencesDataStoreModule {

    @Provides
    @Singleton
    @AppPreferencesDataStore
    fun provideAppPreferencesDataStore(
        @ApplicationContext context: Context
    ): DataStore<Preferences> = context.appPreferencesDataStore
}

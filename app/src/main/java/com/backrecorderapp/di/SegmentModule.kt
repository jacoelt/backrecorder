package com.backrecorderapp.di

import com.backrecorderapp.data.segment.AudioDurationProbe
import com.backrecorderapp.data.segment.MediaExtractorDurationProbe
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class SegmentModule {

    @Binds
    abstract fun bindAudioDurationProbe(probe: MediaExtractorDurationProbe): AudioDurationProbe
}

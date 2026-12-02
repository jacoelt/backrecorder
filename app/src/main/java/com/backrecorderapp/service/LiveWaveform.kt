package com.backrecorderapp.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** The amplitudes captured so far for the segment [segmentId], which has no waveform file yet. */
class LiveSegmentWaveform(val segmentId: String, val amplitudes: FloatArray)

/**
 * The open segment's amplitudes, published by [RecordingService] as they are captured (#173).
 *
 * A segment's waveform file is written only when it is rotated or closed, so without this the
 * minute being recorded draws nothing. Keyed by segment id so a reader *substitutes* it for that
 * segment's file rather than appending it: the file is written before the next segment's id is
 * published, so a reader never counts the same minute twice across a rotation.
 *
 * Deliberately never cleared when a segment closes: what was last published for it is exactly
 * what its file holds, whereas clearing would blank that minute until the reader next reloads the
 * files, which happens on Room's schedule rather than the service's.
 */
@Singleton
class LiveWaveform @Inject constructor() {

    private val _current = MutableStateFlow<LiveSegmentWaveform?>(null)
    val current: StateFlow<LiveSegmentWaveform?> = _current.asStateFlow()

    fun publish(segmentId: String, amplitudes: List<Float>) {
        _current.value = LiveSegmentWaveform(segmentId, amplitudes.toFloatArray())
    }
}

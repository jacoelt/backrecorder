package com.backrecorderapp.data.waveform

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class WaveformRepository @Inject constructor() {

    companion object {
        const val SAMPLE_INTERVAL_MS = 200L // 5 Hz sampling
    }

    fun saveAmplitudes(file: File, amplitudes: List<Float>) {
        val buffer = ByteBuffer.allocate(amplitudes.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (amplitude in amplitudes) {
            buffer.putFloat(amplitude)
        }
        file.writeBytes(buffer.array())
    }

    /**
     * Empty when the file cannot be read. No `exists()` check first: retention deletes files while
     * the main screen reads them, so one can vanish between the check and the read (#262). Any
     * read error counts, since a missing drawing is not worth the process the recording runs in.
     */
    fun loadAmplitudes(file: File): FloatArray {
        val bytes = try {
            file.readBytes()
        } catch (e: IOException) {
            return floatArrayOf()
        }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = bytes.size / 4
        return FloatArray(count) { buffer.getFloat() }
    }
}

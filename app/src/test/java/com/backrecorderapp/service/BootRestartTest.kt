package com.backrecorderapp.service

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Test

class BootRestartTest {

    @Test
    fun `nothing happens at boot when no recording was running`() {
        assertEquals(BootRestart.NONE, bootRestartFor(wasRecording = false, sdkInt = Build.VERSION_CODES.O))
        assertEquals(BootRestart.NONE, bootRestartFor(wasRecording = false, sdkInt = 36))
    }

    @Test
    fun `before Android 11 the service is restarted straight from boot`() {
        assertEquals(BootRestart.RESTART, bootRestartFor(wasRecording = true, sdkInt = Build.VERSION_CODES.O))
        assertEquals(BootRestart.RESTART, bootRestartFor(wasRecording = true, sdkInt = Build.VERSION_CODES.Q))
    }

    @Test
    fun `from Android 11 a boot never starts a recording the microphone is withheld from`() {
        for (sdk in Build.VERSION_CODES.R..36) {
            assertEquals("API $sdk", BootRestart.OFFER_RESUME, bootRestartFor(wasRecording = true, sdkInt = sdk))
        }
    }
}

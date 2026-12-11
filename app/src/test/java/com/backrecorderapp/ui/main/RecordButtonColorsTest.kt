package com.backrecorderapp.ui.main

import androidx.compose.material3.ColorScheme
import com.backrecorderapp.ui.theme.DarkColorScheme
import com.backrecorderapp.ui.theme.LightColorScheme
import com.backrecorderapp.ui.theme.WCAG_AA_NORMAL_TEXT
import com.backrecorderapp.ui.theme.contrastRatio
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordButtonColorsTest {

    @Test
    fun stopLabelMeetsWcagAaInLightTheme() = assertLabelReadable(isRecording = true, scheme = LightColorScheme)

    @Test
    fun stopLabelMeetsWcagAaInDarkTheme() = assertLabelReadable(isRecording = true, scheme = DarkColorScheme)

    @Test
    fun startLabelMeetsWcagAaInLightTheme() = assertLabelReadable(isRecording = false, scheme = LightColorScheme)

    @Test
    fun startLabelMeetsWcagAaInDarkTheme() = assertLabelReadable(isRecording = false, scheme = DarkColorScheme)

    @Test
    fun stopKeepsItsNeutralContainerSoItStaysDistinctFromStart() {
        listOf(LightColorScheme, DarkColorScheme).forEach { scheme ->
            val stop = recordButtonColors(isRecording = true, scheme = scheme)
            val start = recordButtonColors(isRecording = false, scheme = scheme)

            assertEquals(scheme.surfaceVariant, stop.container)
            assertNotEquals(stop.container, start.container)
        }
    }

    private fun assertLabelReadable(isRecording: Boolean, scheme: ColorScheme) {
        val colors = recordButtonColors(isRecording, scheme)
        val ratio = contrastRatio(colors.content, colors.container)
        val label = if (isRecording) "Stop" else "Start"
        assertTrue("$label label contrast $ratio:1 is below WCAG AA $WCAG_AA_NORMAL_TEXT:1", ratio >= WCAG_AA_NORMAL_TEXT)
    }
}

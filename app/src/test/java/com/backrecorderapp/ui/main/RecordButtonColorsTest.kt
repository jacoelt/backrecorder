package com.backrecorderapp.ui.main

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.backrecorderapp.ui.theme.DarkColorScheme
import com.backrecorderapp.ui.theme.LightColorScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordButtonColorsTest {

    @Test
    fun stopLabelMeetsWcagAaInLightTheme() = assertStopReadable(LightColorScheme)

    @Test
    fun stopLabelMeetsWcagAaInDarkTheme() = assertStopReadable(DarkColorScheme)

    @Test
    fun stopKeepsItsNeutralContainerSoItStaysDistinctFromStart() {
        val stop = recordButtonColors(isRecording = true, scheme = LightColorScheme)
        val start = recordButtonColors(isRecording = false, scheme = LightColorScheme)

        assertEquals(LightColorScheme.surfaceVariant, stop.container)
        assertEquals(LightColorScheme.error, start.container)
    }

    @Test
    fun startKeepsItsWhiteLabelOnTheErrorContainer() {
        listOf(LightColorScheme, DarkColorScheme).forEach { scheme ->
            assertEquals(scheme.onPrimary, recordButtonColors(isRecording = false, scheme = scheme).content)
        }
    }

    private fun assertStopReadable(scheme: ColorScheme) {
        val stop = recordButtonColors(isRecording = true, scheme = scheme)
        val ratio = contrastRatio(stop.content, stop.container)
        assertTrue("Stop label contrast $ratio:1 is below WCAG AA 4.5:1", ratio >= 4.5)
    }

    private fun contrastRatio(a: Color, b: Color): Double {
        val lighter = maxOf(a.luminance(), b.luminance())
        val darker = minOf(a.luminance(), b.luminance())
        return (lighter + 0.05) / (darker + 0.05).toDouble()
    }
}

package com.backrecorderapp.ui.disclaimer

import androidx.compose.material3.ColorScheme
import com.backrecorderapp.ui.theme.DarkColorScheme
import com.backrecorderapp.ui.theme.LightColorScheme
import com.backrecorderapp.ui.theme.WCAG_AA_NORMAL_TEXT
import com.backrecorderapp.ui.theme.contrastRatio
import org.junit.Assert.assertTrue
import org.junit.Test

class AcceptButtonColorsTest {

    @Test
    fun acceptLabelMeetsWcagAaInLightTheme() = assertLabelReadable(LightColorScheme)

    @Test
    fun acceptLabelMeetsWcagAaInDarkTheme() = assertLabelReadable(DarkColorScheme)

    private fun assertLabelReadable(scheme: ColorScheme) {
        val colors = acceptButtonColors(scheme)
        val ratio = contrastRatio(colors.content, colors.container)
        assertTrue("Accept label contrast $ratio:1 is below WCAG AA $WCAG_AA_NORMAL_TEXT:1", ratio >= WCAG_AA_NORMAL_TEXT)
    }
}

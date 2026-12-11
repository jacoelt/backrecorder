package com.backrecorderapp.ui.theme

import androidx.compose.material3.ColorScheme
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorSchemeContrastTest {

    @Test
    fun onErrorIsReadableOnErrorInLightTheme() = assertErrorRolesReadable(LightColorScheme)

    @Test
    fun onErrorIsReadableOnErrorInDarkTheme() = assertErrorRolesReadable(DarkColorScheme)

    @Test
    fun errorTextStaysReadableOnTheDarkSchemeBackground() {
        val ratio = contrastRatio(DarkColorScheme.error, DarkColorScheme.background)
        assertTrue("Error text contrast $ratio:1 is below WCAG AA $WCAG_AA_NORMAL_TEXT:1", ratio >= WCAG_AA_NORMAL_TEXT)
    }

    private fun assertErrorRolesReadable(scheme: ColorScheme) {
        val onError = contrastRatio(scheme.onError, scheme.error)
        assertTrue("onError contrast $onError:1 is below WCAG AA $WCAG_AA_NORMAL_TEXT:1", onError >= WCAG_AA_NORMAL_TEXT)

        val onErrorContainer = contrastRatio(scheme.onErrorContainer, scheme.errorContainer)
        assertTrue(
            "onErrorContainer contrast $onErrorContainer:1 is below WCAG AA $WCAG_AA_NORMAL_TEXT:1",
            onErrorContainer >= WCAG_AA_NORMAL_TEXT
        )
    }
}

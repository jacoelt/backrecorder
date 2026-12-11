package com.backrecorderapp.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

internal const val WCAG_AA_NORMAL_TEXT = 4.5

internal fun contrastRatio(foreground: Color, background: Color): Double {
    val lighter = maxOf(foreground.luminance(), background.luminance()).toDouble()
    val darker = minOf(foreground.luminance(), background.luminance()).toDouble()
    return (lighter + 0.05) / (darker + 0.05)
}

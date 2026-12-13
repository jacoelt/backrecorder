package com.backrecorderapp.ui.disclaimer

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color

internal data class AcceptButtonColors(val container: Color, val content: Color)

// ButtonDefaults.buttonColors never calls contentColorFor, so a container override alone keeps the
// onPrimary (white) label: white on error's Red500 is 3.8:1, below WCAG AA. The errorContainer pair
// is the one the Start button uses for the same reason (#175, #185).
internal fun acceptButtonColors(scheme: ColorScheme): AcceptButtonColors =
    AcceptButtonColors(container = scheme.errorContainer, content = scheme.onErrorContainer)

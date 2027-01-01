package com.backrecorderapp.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.backrecorderapp.ui.components.WaveformView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #240: a handle at an edge draws its tab past the Canvas, in the screen's side margin. These
 * presses land in that margin, outside the Canvas bounds, and must still move the handle.
 * It hosts [WaveformView] alone, with no Hilt or MainActivity, on purpose: it pins a stateless
 * composable's touch geometry, which needs the layout around it to be known exactly.
 */
@RunWith(AndroidJUnit4::class)
class WaveformViewEdgeGrabTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val margin = 16.dp
    private val bufferStart = 1_000_000L
    private val bufferEnd = bufferStart + 60 * 60_000L

    private val startFractions = mutableListOf<Float>()
    private val endFractions = mutableListOf<Float>()

    private fun showWaveform(selectionStart: Long, selectionEnd: Long) {
        composeRule.setContent {
            Box(Modifier.fillMaxWidth().padding(horizontal = margin)) {
                WaveformView(
                    waveformData = floatArrayOf(),
                    bufferStartTime = bufferStart,
                    bufferEndTime = bufferEnd,
                    selectionStartTime = selectionStart,
                    selectionEndTime = selectionEnd,
                    onSelectionStartChanged = { startFractions += fractionOf(it) },
                    onSelectionEndChanged = { endFractions += fractionOf(it) },
                    modifier = Modifier.fillMaxWidth(),
                    touchOverhang = margin,
                )
            }
        }
    }

    @Test
    fun startTabAtTheRightEdgeIsGrabbedInTheMargin() {
        showWaveform(selectionStart = bufferEnd, selectionEnd = bufferEnd)
        var expected = 0f

        composeRule.onRoot().performTouchInput {
            // Top half (the start handle's), inside its 100 dp exclusion strip.
            val y = 70.dp.toPx()
            val fromX = width - 8.dp.toPx()
            val toX = fromX - width / 2f
            expected = drawnFraction(toX, width.toFloat(), margin.toPx())
            down(Offset(fromX, y))
            moveTo(Offset(fromX - width / 4f, y))
            moveTo(Offset(toX, y))
            up()
        }
        composeRule.waitForIdle()

        assertTrue("start handle not moved: $startFractions", startFractions.isNotEmpty())
        assertEquals(expected, startFractions.last(), 0.01f)
        assertTrue("end handle moved: $endFractions", endFractions.isEmpty())
    }

    @Test
    fun endTabAtTheLeftEdgeIsGrabbedInTheMargin() {
        showWaveform(selectionStart = bufferStart, selectionEnd = bufferStart)
        var expected = 0f

        composeRule.onRoot().performTouchInput {
            // Centre of the bottom handle zone: label 20 + zone 32 + waveform 150 + 16.
            val y = 218.dp.toPx()
            val fromX = 8.dp.toPx()
            val toX = fromX + width / 2f
            expected = drawnFraction(toX, width.toFloat(), margin.toPx())
            down(Offset(fromX, y))
            moveTo(Offset(fromX + width / 4f, y))
            moveTo(Offset(toX, y))
            up()
        }
        composeRule.waitForIdle()

        assertTrue("end handle not moved: $endFractions", endFractions.isNotEmpty())
        assertEquals(expected, endFractions.last(), 0.01f)
        assertTrue("start handle moved: $startFractions", startFractions.isEmpty())
    }

    /** #203: with the whole buffer selected, the end handle moves without the start moving first. */
    @Test
    fun endTabAtTheRightEdgeIsGrabbedInTheMarginWithTheStartAtTheLeftEdge() {
        showWaveform(selectionStart = bufferStart, selectionEnd = bufferEnd)
        var expected = 0f

        composeRule.onRoot().performTouchInput {
            val y = 218.dp.toPx()
            val fromX = width - 8.dp.toPx()
            val toX = width / 2f
            expected = drawnFraction(toX, width.toFloat(), margin.toPx())
            down(Offset(fromX, y))
            moveTo(Offset(width * 0.75f, y))
            moveTo(Offset(toX, y))
            up()
        }
        composeRule.waitForIdle()

        assertTrue("end handle not moved: $endFractions", endFractions.isNotEmpty())
        assertEquals(expected, endFractions.last(), 0.01f)
        assertTrue("start handle moved: $startFractions", startFractions.isEmpty())
    }

    private fun fractionOf(time: Long) = (time - bufferStart).toFloat() / (bufferEnd - bufferStart)

    private fun drawnFraction(x: Float, surfaceWidth: Float, marginPx: Float) =
        (x - marginPx) / (surfaceWidth - 2 * marginPx)
}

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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #240: a handle at an edge draws its tab past the Canvas, in the screen's side margin. These
 * presses land in that margin, outside the Canvas bounds, which is where they used to be lost.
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
                    onSelectionStartChanged = { startFractions += it },
                    onSelectionEndChanged = { endFractions += it },
                    modifier = Modifier.fillMaxWidth(),
                    touchOverhang = margin,
                )
            }
        }
    }

    @Test
    fun startTabAtTheRightEdgeIsGrabbedInTheMargin() {
        showWaveform(selectionStart = bufferEnd, selectionEnd = bufferEnd)

        composeRule.onRoot().performTouchInput {
            val y = 70.dp.toPx()
            val fromX = width - 8.dp.toPx()
            down(Offset(fromX, y))
            moveTo(Offset(fromX - width / 4f, y))
            moveTo(Offset(fromX - width / 2f, y))
            up()
        }
        composeRule.waitForIdle()

        assertTrue("start handle not moved: $startFractions", startFractions.any { it < 1f })
        assertTrue("end handle moved: $endFractions", endFractions.isEmpty())
    }

    @Test
    fun endTabAtTheLeftEdgeIsGrabbedInTheMargin() {
        showWaveform(selectionStart = bufferStart, selectionEnd = bufferStart)

        composeRule.onRoot().performTouchInput {
            val y = 218.dp.toPx()
            val fromX = 8.dp.toPx()
            down(Offset(fromX, y))
            moveTo(Offset(fromX + width / 4f, y))
            moveTo(Offset(fromX + width / 2f, y))
            up()
        }
        composeRule.waitForIdle()

        assertTrue("end handle not moved: $endFractions", endFractions.any { it > 0f })
        assertTrue("start handle moved: $startFractions", startFractions.isEmpty())
    }
}

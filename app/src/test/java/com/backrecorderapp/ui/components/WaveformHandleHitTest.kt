package com.backrecorderapp.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WaveformHandleHitTest {

    // Device geometry from #240: screen 1080 px wide, 16 dp margins = 44 px, so the drawing spans
    // x 44–1036 and the touch surface 0–1080.
    private val surfaceWidth = 1080f
    private val surfaceHeight = 700f
    private val overhang = 44f
    private val grab = 132f
    private val topY = 100f
    private val bottomY = 600f

    private fun press(x: Float, y: Float, start: Float, end: Float) =
        handleUnderPress(x, y, surfaceWidth, surfaceHeight, overhang, start, end, grab)

    @Test
    fun startTabAtRightEdgeIsGrabbedInTheMargin() {
        listOf(1039f, 1045f, 1055f, 1067f, 1079f).forEach { x ->
            assertEquals("x=$x", SelectionHandle.START, press(x, topY, start = 1f, end = 1f))
        }
    }

    @Test
    fun endTabAtLeftEdgeIsGrabbedInTheMargin() {
        listOf(0f, 10f, 30f, 43f).forEach { x ->
            assertEquals("x=$x", SelectionHandle.END, press(x, bottomY, start = 0f, end = 0f))
        }
    }

    @Test
    fun halvesSeparateHandlesSittingTogether() {
        assertEquals(SelectionHandle.START, press(540f, topY, start = 0.5f, end = 0.5f))
        assertEquals(SelectionHandle.END, press(540f, bottomY, start = 0.5f, end = 0.5f))
    }

    @Test
    fun pressAwayFromTheHandleInItsHalfIsLeftForScrolling() {
        assertNull(press(540f, topY, start = 0f, end = 1f))
        assertNull(press(540f, bottomY, start = 0f, end = 1f))
    }

    @Test
    fun pressNearTheOtherHandleInTheWrongHalfIsLeftForScrolling() {
        assertNull(press(1036f, topY, start = 0f, end = 1f))
        assertNull(press(44f, bottomY, start = 0f, end = 1f))
    }

    @Test
    fun fractionIsMeasuredAgainstTheDrawnWidth() {
        assertEquals(0f, fractionAt(44f, surfaceWidth, overhang), 1e-6f)
        assertEquals(0.5f, fractionAt(540f, surfaceWidth, overhang), 1e-6f)
        assertEquals(1f, fractionAt(1036f, surfaceWidth, overhang), 1e-6f)
        assertEquals(0f, fractionAt(10f, surfaceWidth, overhang), 1e-6f)
        assertEquals(1f, fractionAt(1075f, surfaceWidth, overhang), 1e-6f)
    }

    @Test
    fun noOverhangKeepsTheCanvasMapping() {
        assertEquals(0.25f, fractionAt(250f, 1000f, 0f), 1e-6f)
        assertEquals(SelectionHandle.START, handleUnderPress(250f, 10f, 1000f, 100f, 0f, 0.25f, 1f, 5f))
    }

    @Test
    fun midlineBelongsToTheEndHandleAndADegenerateWidthGrabsNothing() {
        assertEquals(SelectionHandle.END, press(540f, surfaceHeight / 2f, start = 0.5f, end = 0.5f))
        assertNull(handleUnderPress(10f, 10f, 80f, 100f, 40f, 0.5f, 0.5f, 132f))
        assertEquals(0f, fractionAt(10f, 80f, 40f), 0f)
    }
}

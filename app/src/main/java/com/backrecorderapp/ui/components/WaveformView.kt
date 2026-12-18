package com.backrecorderapp.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.backrecorderapp.R
import com.backrecorderapp.util.TimeUtils
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Test tag on the drawn [Canvas], whose width is the waveform's drawn width. It carries no
 * semantics of its own, so an instrumented test has nothing to aim a drag at without it. The
 * gesture surface wraps it and is wider by `touchOverhang` on each side.
 */
const val WAVEFORM_CANVAS_TEST_TAG = "waveform_canvas"

private val HANDLE_ZONE_HEIGHT = 32.dp
private val LABEL_ROW_HEIGHT = 20.dp
private val WAVEFORM_TOTAL_HEIGHT =
    LABEL_ROW_HEIGHT + HANDLE_ZONE_HEIGHT + 150.dp + HANDLE_ZONE_HEIGHT + LABEL_ROW_HEIGHT
private val HANDLE_GRAB_HALF_WIDTH = 48.dp
private val GESTURE_EXCLUSION_HEIGHT = 100.dp

@Composable
fun WaveformView(
    waveformData: FloatArray,
    bufferStartTime: Long,
    bufferEndTime: Long,
    selectionStartTime: Long,
    selectionEndTime: Long,
    onSelectionStartChanged: (Float) -> Unit,
    onSelectionEndChanged: (Float) -> Unit,
    modifier: Modifier = Modifier,
    touchOverhang: Dp = 0.dp,
    selectionFollowsLive: Boolean = false,
) {
    val waveformColor = MaterialTheme.colorScheme.onSurfaceVariant
    val selectionColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)
    val handleColor = MaterialTheme.colorScheme.primary
    // The start of a following selection moves with the live edge (#197); the recording
    // indicator's colour says so.
    val startHandleColor = if (selectionFollowsLive) MaterialTheme.colorScheme.error else handleColor
    val tickColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    val timeRange = bufferEndTime - bufferStartTime

    val selectionStartFraction = if (timeRange > 0) {
        ((selectionStartTime - bufferStartTime).toFloat() / timeRange).coerceIn(0f, 1f)
    } else 0f

    val selectionEndFraction = if (timeRange > 0) {
        ((selectionEndTime - bufferStartTime).toFloat() / timeRange).coerceIn(0f, 1f)
    } else 1f

    val downsampled = remember(waveformData) {
        downsampleAmplitudes(waveformData, 800)
    }

    // Captured-by-reference so the gesture loop reads the latest values
    // without restarting the pointerInput coroutine.
    val currentStartFraction by rememberUpdatedState(selectionStartFraction)
    val currentEndFraction by rememberUpdatedState(selectionEndFraction)
    val onStartChanged by rememberUpdatedState(onSelectionStartChanged)
    val onEndChanged by rememberUpdatedState(onSelectionEndChanged)

    // The touch surface is wider than the drawing by touchOverhang on each side (#240): the tabs
    // are drawn past the Canvas edges when a handle sits at one, and Compose only delivers a press
    // to a node whose bounds contain it, so a pointerInput on the Canvas never saw a press on them.
    Box(
        modifier = modifier
            .overhangHorizontally(touchOverhang)
            .pointerInput(touchOverhang) {
                val overhangPx = touchOverhang.toPx()
                val grabHalfWidthPx = HANDLE_GRAB_HALF_WIDTH.toPx()

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val handle = handleUnderPress(
                        pressX = down.position.x,
                        pressY = down.position.y,
                        surfaceWidth = size.width.toFloat(),
                        surfaceHeight = size.height.toFloat(),
                        overhangPx = overhangPx,
                        startFraction = currentStartFraction,
                        endFraction = currentEndFraction,
                        grabHalfWidthPx = grabHalfWidthPx,
                    ) ?: return@awaitEachGesture
                    down.consume()

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        val fraction = fractionAt(change.position.x, size.width.toFloat(), overhangPx)
                        when (handle) {
                            SelectionHandle.START -> onStartChanged(fraction)
                            SelectionHandle.END -> onEndChanged(fraction)
                        }
                        change.consume()
                    }
                }
            }
    ) {
        // Once the grab zone reaches the screen edge, gesture navigation's back gesture claims
        // presses there first. Android honours at most 200 dp of exclusion per edge, so each
        // handle excludes only GESTURE_EXCLUSION_HEIGHT next to its own tab, never the full height.
        // Accepted residual: the viewport is the whole window (#71), so when scrolled the strip can
        // sit under the top bar and block back swipes beside the tab there.
        Box(
            Modifier
                .grabZonePlacement({ currentStartFraction }, touchOverhang, SelectionHandle.START)
                .systemGestureExclusion { Rect(Offset.Zero, it.size.toSize()) }
        )
        Box(
            Modifier
                .grabZonePlacement({ currentEndFraction }, touchOverhang, SelectionHandle.END)
                .systemGestureExclusion { Rect(Offset.Zero, it.size.toSize()) }
        )

        Box(modifier = Modifier.padding(horizontal = touchOverhang)) {
            // Labels are declared first so they sit BEHIND the Canvas in Z-order.
            // Top labels overlay — positioned at the top of the canvas.
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(LABEL_ROW_HEIGHT)
                    .padding(horizontal = 4.dp),
            ) {
                Text(
                    text = TimeUtils.formatTime(selectionStartTime),
                    style = MaterialTheme.typography.labelSmall,
                    color = startHandleColor
                )
                Box(modifier = Modifier.weight(1f))
                Text(
                    text = TimeUtils.formatTime(selectionEndTime),
                    style = MaterialTheme.typography.labelSmall,
                    color = handleColor
                )
            }

            // Bottom labels overlay
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(LABEL_ROW_HEIGHT)
                    .padding(horizontal = 4.dp),
            ) {
                Text(
                    text = TimeUtils.formatTime(bufferStartTime),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    val duration = TimeUtils.durationString(selectionEndTime - selectionStartTime)
                    Text(
                        text = if (selectionFollowsLive) {
                            stringResource(R.string.waveform_selection_following_live, duration)
                        } else {
                            stringResource(R.string.waveform_selection_length, duration)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = handleColor
                    )
                }
                Text(
                    text = TimeUtils.formatTime(bufferEndTime),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Canvas (top layer) — draws the waveform, selection, and handles. Handles are drawn
            // only in the handle zones, so labels remain visible through the transparent label
            // regions of the canvas.
            Canvas(
                modifier = Modifier
                    .testTag(WAVEFORM_CANVAS_TEST_TAG)
                    .fillMaxWidth()
                    .height(WAVEFORM_TOTAL_HEIGHT)
            ) {
                val canvasWidth = size.width
                val canvasHeight = size.height
                val handleZonePx = HANDLE_ZONE_HEIGHT.toPx()
                val labelPx = LABEL_ROW_HEIGHT.toPx()
                val waveformTop = labelPx + handleZonePx
                val waveformBottom = canvasHeight - labelPx - handleZonePx
                val waveformHeight = waveformBottom - waveformTop
                val centerY = waveformTop + waveformHeight / 2

                // Selection region
                val selStartX = selectionStartFraction * canvasWidth
                val selEndX = selectionEndFraction * canvasWidth
                drawRect(
                    color = selectionColor,
                    topLeft = Offset(selStartX, waveformTop),
                    size = Size(selEndX - selStartX, waveformHeight)
                )

                // Waveform bars
                if (downsampled.isNotEmpty()) {
                    val barWidth = canvasWidth / downsampled.size
                    for (i in downsampled.indices) {
                        val amplitude = downsampled[i]
                        val barHeight = amplitude * waveformHeight * 0.8f
                        val x = i * barWidth

                        drawLine(
                            color = waveformColor,
                            start = Offset(x + barWidth / 2, centerY - barHeight / 2),
                            end = Offset(x + barWidth / 2, centerY + barHeight / 2),
                            strokeWidth = (barWidth * 0.6f).coerceAtLeast(1f)
                        )
                    }
                }

                // Hourly tick marks
                if (timeRange > 0) {
                    drawHourlyTicks(bufferStartTime, bufferEndTime, canvasWidth, waveformBottom, tickColor)
                }

                // Cursor lines through waveform zone
                drawLine(
                    color = startHandleColor,
                    start = Offset(selStartX, waveformTop),
                    end = Offset(selStartX, waveformBottom),
                    strokeWidth = 3f
                )
                drawLine(
                    color = handleColor,
                    start = Offset(selEndX, waveformTop),
                    end = Offset(selEndX, waveformBottom),
                    strokeWidth = 3f
                )

                // Handle tabs in the handle zones (between label area and waveform)
                drawStartHandle(selStartX, labelPx, waveformTop, startHandleColor)
                drawEndHandle(selEndX, waveformBottom, canvasHeight - labelPx, handleColor)
            }
        }
    }
}

internal enum class SelectionHandle { START, END }

/**
 * Which handle a press grabs, in the coordinates of the touch surface, which is [overhangPx] wider
 * than the drawing on each side. The start handle owns the top half and the end handle the bottom
 * half, which is also what separates them when both sit at the same spot.
 */
internal fun handleUnderPress(
    pressX: Float,
    pressY: Float,
    surfaceWidth: Float,
    surfaceHeight: Float,
    overhangPx: Float,
    startFraction: Float,
    endFraction: Float,
    grabHalfWidthPx: Float,
): SelectionHandle? {
    val drawnWidth = surfaceWidth - 2 * overhangPx
    if (drawnWidth <= 0f) return null
    val inTopHalf = pressY < surfaceHeight / 2f
    val handle = if (inTopHalf) SelectionHandle.START else SelectionHandle.END
    val fraction = if (inTopHalf) startFraction else endFraction
    val lineX = overhangPx + fraction * drawnWidth
    return if (abs(pressX - lineX) <= grabHalfWidthPx) handle else null
}

/** The drawn-waveform fraction under [x] on the touch surface, so the handle tracks the finger. */
internal fun fractionAt(x: Float, surfaceWidth: Float, overhangPx: Float): Float {
    val drawnWidth = surfaceWidth - 2 * overhangPx
    if (drawnWidth <= 0f) return 0f
    return ((x - overhangPx) / drawnWidth).coerceIn(0f, 1f)
}

/**
 * Measures the content [overhang] wider on each side, reports the incoming width and places the
 * content at -[overhang], so presses in the parent's side padding fall inside this node's bounds.
 */
private fun Modifier.overhangHorizontally(overhang: Dp): Modifier = layout { measurable, constraints ->
    val extra = overhang.roundToPx() * 2
    val placeable = measurable.measure(
        constraints.copy(
            minWidth = constraints.minWidth + extra,
            maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth + extra else Constraints.Infinity,
        )
    )
    layout((placeable.width - extra).coerceAtLeast(0), placeable.height) {
        placeable.place(-extra / 2, 0)
    }
}

/**
 * Sizes and places a handle's gesture-exclusion zone. The position is read in the placement
 * block, so a handle drag re-places the zone without remeasuring, and re-placing is what makes
 * systemGestureExclusion publish the new rect.
 */
private fun Modifier.grabZonePlacement(
    fraction: () -> Float,
    overhang: Dp,
    handle: SelectionHandle,
): Modifier = layout { measurable, constraints ->
    val overhangPx = overhang.roundToPx()
    val halfWidthPx = HANDLE_GRAB_HALF_WIDTH.roundToPx()
    val heightPx = GESTURE_EXCLUSION_HEIGHT.roundToPx()
    val placeable = measurable.measure(Constraints.fixed(halfWidthPx * 2, heightPx))
    val drawnWidth = (constraints.maxWidth - 2 * overhangPx).coerceAtLeast(0)
    val y = when (handle) {
        SelectionHandle.START -> 0
        SelectionHandle.END -> WAVEFORM_TOTAL_HEIGHT.roundToPx() - heightPx
    }
    // As wide as the parent, so the Box places it at x = 0 under RTL too; place() is not mirrored.
    layout(constraints.maxWidth, 0) {
        val lineX = overhangPx + (fraction() * drawnWidth).roundToInt()
        placeable.place(lineX - halfWidthPx, y)
    }
}

private fun DrawScope.drawHourlyTicks(
    startTime: Long,
    endTime: Long,
    canvasWidth: Float,
    waveformBottom: Float,
    tickColor: Color
) {
    val timeRange = endTime - startTime
    val firstHour = ((startTime / 3_600_000) + 1) * 3_600_000

    var tickTime = firstHour
    while (tickTime < endTime) {
        val fraction = (tickTime - startTime).toFloat() / timeRange
        val x = fraction * canvasWidth

        drawLine(
            color = tickColor,
            start = Offset(x, waveformBottom - 12f),
            end = Offset(x, waveformBottom),
            strokeWidth = 1f
        )

        tickTime += 3_600_000
    }
}

private fun DrawScope.drawStartHandle(x: Float, topY: Float, bottomY: Float, color: Color) {
    // Tab handle in the start handle zone, extending right from the cursor line.
    val handleWidth = 36f
    val cornerSize = 8f
    val path = Path().apply {
        moveTo(x, bottomY)
        lineTo(x, topY)
        lineTo(x + handleWidth, topY)
        lineTo(x + handleWidth, bottomY - cornerSize)
        lineTo(x + cornerSize, bottomY)
        close()
    }
    drawPath(path, color)
}

private fun DrawScope.drawEndHandle(x: Float, topY: Float, bottomY: Float, color: Color) {
    // Tab handle in the end handle zone, extending left from the cursor line.
    val handleWidth = 36f
    val cornerSize = 8f
    val path = Path().apply {
        moveTo(x, topY)
        lineTo(x, bottomY)
        lineTo(x - handleWidth, bottomY)
        lineTo(x - handleWidth, topY + cornerSize)
        lineTo(x - cornerSize, topY)
        close()
    }
    drawPath(path, color)
}

private fun downsampleAmplitudes(amplitudes: FloatArray, targetSize: Int): FloatArray {
    if (amplitudes.isEmpty() || targetSize <= 0) return floatArrayOf()
    if (amplitudes.size <= targetSize) return amplitudes

    val result = FloatArray(targetSize)
    val bucketSize = amplitudes.size.toFloat() / targetSize
    for (i in 0 until targetSize) {
        val start = (i * bucketSize).toInt()
        val end = ((i + 1) * bucketSize).toInt().coerceAtMost(amplitudes.size)
        var peak = 0f
        for (j in start until end) {
            if (amplitudes[j] > peak) peak = amplitudes[j]
        }
        result[i] = peak
    }
    return result
}

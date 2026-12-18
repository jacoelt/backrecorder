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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.backrecorderapp.R
import com.backrecorderapp.domain.RecordedTimeline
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
private val GAP_MARKER_WIDTH = 16.dp

@Composable
fun WaveformView(
    waveformData: FloatArray,
    bufferStartTime: Long,
    bufferEndTime: Long,
    selectionStartTime: Long,
    selectionEndTime: Long,
    onSelectionStartChanged: (Long) -> Unit,
    onSelectionEndChanged: (Long) -> Unit,
    modifier: Modifier = Modifier,
    touchOverhang: Dp = 0.dp,
    selectionFollowsLive: Boolean = false,
    timeline: RecordedTimeline = RecordedTimeline.fromIntervals(listOf(bufferStartTime to bufferEndTime)),
) {
    val waveformColor = MaterialTheme.colorScheme.onSurfaceVariant
    val selectionColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)
    val handleColor = MaterialTheme.colorScheme.primary
    // The start of a following selection moves with the live edge (#197); the recording
    // indicator's colour says so.
    val startHandleColor = if (selectionFollowsLive) MaterialTheme.colorScheme.error else handleColor
    val tickColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    val gapColor = MaterialTheme.colorScheme.outline
    val gapLabelStyle = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
    val textMeasurer = rememberTextMeasurer()
    val gapLabels = timeline.gaps.map {
        stringResource(R.string.waveform_gap_label, TimeUtils.compactDuration(it.duration))
    }

    // The axis needs the drawn width, which only layout knows; the gesture loop and the drawing
    // both rebuild it from the width they are handed, so this one only feeds the fractions below.
    var drawnWidthPx by remember { mutableFloatStateOf(0f) }
    val gapMarkerWidthPx = with(LocalDensity.current) { GAP_MARKER_WIDTH.toPx() }
    val axis = remember(timeline, drawnWidthPx, gapMarkerWidthPx) {
        WaveformAxis(timeline, drawnWidthPx, gapMarkerWidthPx)
    }
    val selectionStartFraction = fractionOf(axis.xOf(selectionStartTime), drawnWidthPx, default = 0f)
    val selectionEndFraction = fractionOf(axis.xOf(selectionEndTime), drawnWidthPx, default = 1f)

    val downsampled = remember(waveformData) {
        downsampleAmplitudes(waveformData, 800)
    }

    // Captured-by-reference so the gesture loop reads the latest values
    // without restarting the pointerInput coroutine.
    val currentAxis by rememberUpdatedState(axis)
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
                        val drawnWidth = size.width - 2 * overhangPx
                        val time = currentAxis.timeAt(fraction * drawnWidth, handle)
                        when (handle) {
                            SelectionHandle.START -> onStartChanged(time)
                            SelectionHandle.END -> onEndChanged(time)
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
                // The date only matters once the selection reaches into another day (#239).
                val showDay = TimeUtils.daysAgo(selectionStartTime, selectionEndTime) != 0
                Text(
                    text = handleLabel(selectionStartTime, showDay),
                    style = MaterialTheme.typography.labelSmall,
                    color = startHandleColor
                )
                Box(modifier = Modifier.weight(1f))
                Text(
                    text = handleLabel(selectionEndTime, showDay),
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
                    val recorded = TimeUtils.durationString(
                        timeline.recordedBetween(selectionStartTime, selectionEndTime)
                    )
                    val span = TimeUtils.compactDuration(selectionEndTime - selectionStartTime)
                    val spansGap = timeline.gapsWithin(selectionStartTime, selectionEndTime).isNotEmpty()
                    Text(
                        text = when {
                            selectionFollowsLive && spansGap ->
                                stringResource(R.string.waveform_selection_following_live_across_gap, recorded, span)
                            selectionFollowsLive ->
                                stringResource(R.string.waveform_selection_following_live, recorded)
                            spansGap -> stringResource(R.string.waveform_selection_across_gap, recorded, span)
                            else -> stringResource(R.string.waveform_selection_length, recorded)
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
                    .onSizeChanged { drawnWidthPx = it.width.toFloat() }
            ) {
                val canvasWidth = size.width
                val drawAxis = WaveformAxis(timeline, canvasWidth, gapMarkerWidthPx)
                val canvasHeight = size.height
                val handleZonePx = HANDLE_ZONE_HEIGHT.toPx()
                val labelPx = LABEL_ROW_HEIGHT.toPx()
                val waveformTop = labelPx + handleZonePx
                val waveformBottom = canvasHeight - labelPx - handleZonePx
                val waveformHeight = waveformBottom - waveformTop
                val centerY = waveformTop + waveformHeight / 2

                // Selection region
                val selStartX = drawAxis.xOf(selectionStartTime)
                val selEndX = drawAxis.xOf(selectionEndTime)
                drawRect(
                    color = selectionColor,
                    topLeft = Offset(selStartX, waveformTop),
                    size = Size(selEndX - selStartX, waveformHeight)
                )

                // Waveform bars, laid out on recorded time: a pause takes no width but its marker's.
                if (downsampled.isNotEmpty()) {
                    val barWidth = drawAxis.recordedWidth / downsampled.size
                    for (i in downsampled.indices) {
                        val amplitude = downsampled[i]
                        val barHeight = amplitude * waveformHeight * 0.8f
                        val x = drawAxis.xOfRecordedFraction((i + 0.5f) / downsampled.size)

                        drawLine(
                            color = waveformColor,
                            start = Offset(x, centerY - barHeight / 2),
                            end = Offset(x, centerY + barHeight / 2),
                            strokeWidth = (barWidth * 0.6f).coerceAtLeast(1f)
                        )
                    }
                }

                drawAxis.gapLefts().forEachIndexed { index, left ->
                    drawGapMarker(left, drawAxis.gapWidth, waveformTop, waveformBottom, gapColor)
                    val label = textMeasurer.measure(gapLabels[index], gapLabelStyle)
                    val labelX = (left + drawAxis.gapWidth / 2 - label.size.width / 2)
                        .coerceIn(0f, (canvasWidth - label.size.width).coerceAtLeast(0f))
                    drawText(label, topLeft = Offset(labelX, waveformTop + 4f))
                }

                if (!timeline.isEmpty) {
                    drawHourlyTicks(timeline, drawAxis, waveformBottom, tickColor)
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

/** Hour boundaries that fall inside recorded audio; one inside a pause has no place on the axis. */
private fun DrawScope.drawHourlyTicks(
    timeline: RecordedTimeline,
    axis: WaveformAxis,
    waveformBottom: Float,
    tickColor: Color
) {
    for (span in timeline.spans) {
        var tickTime = ((span.start / 3_600_000) + 1) * 3_600_000
        while (tickTime < span.end) {
            val x = axis.xOf(tickTime)
            drawLine(
                color = tickColor,
                start = Offset(x, waveformBottom - 12f),
                end = Offset(x, waveformBottom),
                strokeWidth = 1f
            )
            tickTime += 3_600_000
        }
    }
}

/** A zigzag down the middle of the marker's slot, so a pause reads as a break, not as silence. */
private fun DrawScope.drawGapMarker(left: Float, width: Float, top: Float, bottom: Float, color: Color) {
    val centerX = left + width / 2
    val amplitude = width / 4
    val step = 8f
    val path = Path().apply {
        moveTo(centerX, top)
        var y = top
        var toRight = true
        while (y < bottom) {
            y = minOf(y + step, bottom)
            lineTo(if (toRight) centerX + amplitude else centerX - amplitude, y)
            toRight = !toRight
        }
    }
    drawPath(path, color, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2f))
}

private fun fractionOf(x: Float, width: Float, default: Float): Float =
    if (width > 0f) (x / width).coerceIn(0f, 1f) else default

@Composable
private fun handleLabel(time: Long, showDay: Boolean): String {
    val clock = TimeUtils.formatTime(time)
    if (!showDay) return clock
    return when (TimeUtils.daysAgo(time, System.currentTimeMillis())) {
        0 -> stringResource(R.string.waveform_day_today, clock)
        1 -> stringResource(R.string.waveform_day_yesterday, clock)
        else -> TimeUtils.formatDayAndTime(time)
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

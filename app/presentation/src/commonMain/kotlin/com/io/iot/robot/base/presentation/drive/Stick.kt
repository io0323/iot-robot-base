package com.io.iot.robot.base.presentation.drive

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.domain.drive.StickInput
import kotlin.math.hypot
import kotlin.math.min

private const val KNOB = 0.35f

/** 指を離すか、操作が取り消されたら、必ず中央を伝える。 */
@Composable
internal fun Stick(
    description: String,
    active: Boolean,
    onMove: (StickInput, touching: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var input by remember { mutableStateOf(StickInput.CENTER) }
    val currentOnMove by rememberUpdatedState(onMove)
    val colors = MaterialTheme.colorScheme
    val knob = if (active) colors.primary else colors.outline
    Canvas(
        modifier
            .semantics { contentDescription = description }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()

                    fun move(position: Offset) {
                        input = stickInput(position, size)
                        currentOnMove(input, true)
                    }
                    try {
                        move(down.position)
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                            if (change == null || !change.pressed) break
                            change.consume()
                            move(change.position)
                        }
                    } finally {
                        input = StickInput.CENTER
                        currentOnMove(StickInput.CENTER, false)
                    }
                }
            },
    ) {
        val radius = size.minDimension / 2
        drawCircle(colors.surfaceVariant, radius)
        drawCircle(colors.outline, radius - 1.dp.toPx(), style = Stroke(2.dp.toPx()))
        val reach = radius * (1 - KNOB)
        val offset = Offset((input.x * reach).toFloat(), (-input.y * reach).toFloat())
        drawCircle(knob, radius * KNOB, center + offset)
    }
}

private fun stickInput(
    position: Offset,
    size: IntSize,
): StickInput {
    val reach = min(size.width, size.height) / 2.0 * (1 - KNOB)
    val x = (position.x - size.width / 2.0) / reach
    val y = -(position.y - size.height / 2.0) / reach
    // 円の外へ出ても、向きを保ったまま長さだけを1にする
    val length = hypot(x, y).coerceAtLeast(1.0)
    return StickInput(x / length, y / length)
}

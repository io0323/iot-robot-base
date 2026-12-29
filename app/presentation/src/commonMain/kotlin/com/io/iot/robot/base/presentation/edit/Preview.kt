package com.io.iot.robot.base.presentation.edit

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionPose
import com.io.iot.robot.base.domain.action.EyePattern
import com.io.iot.robot.base.domain.action.poseAt
import com.io.iot.robot.base.presentation.actions.text
import com.io.iot.robot.base.presentation.common.oneDecimal
import com.io.iot.robot.base.presentation.common.seconds
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.stringResource
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.roundToInt

private const val PATH_STEP_MS = 100

/** 図の車体の大きさ。形を見せるだけなので、おおよその値でよい。 */
private const val BODY_M = 0.24f
private const val MIN_VIEW_M = 0.8f

/** 確認の再生。端末の中の計算だけで描き、本体へは何も送らない。 */
@Composable
internal fun Preview(
    definition: ActionDefinition,
    modifier: Modifier = Modifier,
) {
    var timeMs by remember(definition) { mutableDoubleStateOf(0.0) }
    var running by remember(definition) { mutableStateOf(false) }
    val lengthMs = definition.durationMs.toDouble()
    LaunchedEffect(definition, running) {
        if (running) {
            val from = if (timeMs >= lengthMs) 0.0 else timeMs
            val start = withFrameNanos { it }
            while (running) {
                timeMs = (from + withFrameNanos { it - start } / 1e6).coerceAtMost(lengthMs)
                // 一時停止を押した直後に、続ける側へ戻さない
                if (timeMs >= lengthMs) running = false
            }
        }
    }
    val pose = definition.poseAt(timeMs)
    Column(modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp), Arrangement.spacedBy(8.dp)) {
        Text(stringResource(Res.string.preview_no_motion), style = MaterialTheme.typography.titleMedium)
        Row(
            Modifier.widthIn(max = 560.dp).fillMaxWidth().align(Alignment.CenterHorizontally),
            Arrangement.spacedBy(8.dp),
        ) {
            val text = poseText(pose)
            val top = stringResource(Res.string.preview_top)
            val side = stringResource(Res.string.preview_side)
            val colors = previewColors()
            val path = remember(definition) { definition.path() }
            Column(Modifier.weight(1f)) {
                Text(top)
                Canvas(Modifier.fillMaxWidth().aspectRatio(1f).semantics { contentDescription = "$top $text" }) {
                    drawFromAbove(pose, path, colors)
                }
            }
            Column(Modifier.weight(1f)) {
                Text(side)
                Canvas(Modifier.fillMaxWidth().aspectRatio(1f).semantics { contentDescription = "$side $text" }) {
                    drawFromSide(pose, colors)
                }
            }
        }
        Text(stringResource(Res.string.preview_time, seconds(timeMs.roundToInt()), seconds(definition.durationMs)))
        val sliderName = stringResource(Res.string.preview_slider)
        Slider(
            value = timeMs.toFloat(),
            onValueChange = {
                running = false
                timeMs = it.toDouble()
            },
            valueRange = 0f..lengthMs.toFloat(),
            modifier = Modifier.semantics { contentDescription = sliderName },
        )
        Button(onClick = { running = !running }) {
            Text(stringResource(if (running) Res.string.preview_pause else Res.string.preview_play))
        }
        Text(poseText(pose))
        if (definition.drives) {
            Text(stringResource(Res.string.preview_drive_note), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun poseText(pose: ActionPose): String {
    val sound = pose.sound?.let { stringResource(it.text) } ?: stringResource(Res.string.unknown_value)
    return stringResource(
        Res.string.preview_pose,
        oneDecimal(pose.panDeg),
        oneDecimal(pose.tiltDeg),
        stringResource(pose.eyes.text),
        sound,
    )
}

private class Palette(
    val body: Color,
    val head: Color,
    val line: Color,
    val path: Color,
)

@Composable
private fun previewColors() =
    MaterialTheme.colorScheme.run { Palette(body = primary, head = secondary, line = onSurface, path = outline) }

/** 前を上、左を左にした、通り道の位置（m）。 */
private fun ActionDefinition.path(): List<Offset> =
    if (drives) {
        (0..durationMs step PATH_STEP_MS).map { poseAt(it.toDouble()).position() } +
            poseAt(durationMs.toDouble()).position()
    } else {
        listOf(Offset.Zero)
    }

private fun ActionPose.position() = Offset(-yM.toFloat(), -xM.toFloat())

private fun DrawScope.drawFromAbove(
    pose: ActionPose,
    path: List<Offset>,
    colors: Palette,
) {
    val bounds =
        Rect(path.minOf { it.x }, path.minOf { it.y }, path.maxOf { it.x }, path.maxOf { it.y }).inflate(BODY_M)
    val scale = size.minDimension / max(MIN_VIEW_M, max(bounds.width, bounds.height))

    fun place(position: Offset) = center + (position - bounds.center) * scale
    drawRect(colors.path, style = Stroke(1.dp.toPx()))
    if (path.size > 1) {
        val line = Path()
        path.map(::place).forEachIndexed { index, at ->
            if (index == 0) line.moveTo(at.x, at.y) else line.lineTo(at.x, at.y)
        }
        drawPath(line, colors.path, style = Stroke(2.dp.toPx()))
    }
    val at = place(pose.position())
    val body = BODY_M * scale
    // 画面の回転は時計回りが正なので、左回りが正の角度の符号を変える
    rotate((-pose.headingRad * 180 / PI).toFloat(), at) {
        drawRect(colors.body, at - Offset(body / 2, body / 2), Size(body, body))
        rotate(-pose.panDeg.toFloat(), at) {
            drawLine(colors.line, at, at - Offset(0f, body * 0.9f), 3.dp.toPx())
            drawCircle(colors.head, body * 0.28f, at)
        }
    }
}

private fun DrawScope.drawFromSide(
    pose: ActionPose,
    colors: Palette,
) {
    drawRect(colors.path, style = Stroke(1.dp.toPx()))
    val unit = size.minDimension
    val ground = size.height * 0.85f
    drawLine(colors.path, Offset(0f, ground), Offset(size.width, ground), 2.dp.toPx())
    // 右を前にする
    drawRect(colors.body, Offset(unit * 0.25f, ground - unit * 0.3f), Size(unit * 0.4f, unit * 0.22f))
    listOf(0.33f, 0.57f).forEach { drawCircle(colors.line, unit * 0.08f, Offset(unit * it, ground - unit * 0.08f)) }
    val neck = Offset(unit * 0.5f, ground - unit * 0.42f)
    drawLine(colors.line, neck, neck + Offset(0f, unit * 0.12f), 4.dp.toPx())
    // 上を向くのが正。右向きの図では、反時計回りになる
    rotate(-pose.tiltDeg.toFloat(), neck) {
        drawRect(colors.head, neck - Offset(unit * 0.12f, unit * 0.16f), Size(unit * 0.26f, unit * 0.2f))
        drawLine(colors.line, neck + Offset(unit * 0.14f, -unit * 0.06f), neck + Offset(unit * 0.3f, -unit * 0.06f), 3f)
        translate(neck.x + unit * 0.06f, neck.y - unit * 0.07f) { drawEye(pose.eyes, unit * 0.045f) }
    }
}

private fun DrawScope.drawEye(
    eyes: EyePattern,
    radius: Float,
) {
    val stroke = Stroke(2.dp.toPx())
    val area = Size(radius * 2, radius * 2)
    val corner = Offset(-radius, -radius)
    when (eyes) {
        EyePattern.NORMAL -> drawCircle(Color.White, radius, Offset.Zero)
        EyePattern.ALERT -> drawCircle(Color.Yellow, radius * 1.3f, Offset.Zero)
        EyePattern.HAPPY -> drawArc(Color.White, 180f, 180f, false, corner, area, style = stroke)
        EyePattern.SLEEPY -> drawArc(Color.White, 0f, 180f, true, corner, area)
        EyePattern.BLINK -> drawLine(Color.White, Offset(-radius, 0f), Offset(radius, 0f), 2.dp.toPx())
        EyePattern.OFF -> drawCircle(Color.DarkGray, radius, Offset.Zero, style = stroke)
    }
}

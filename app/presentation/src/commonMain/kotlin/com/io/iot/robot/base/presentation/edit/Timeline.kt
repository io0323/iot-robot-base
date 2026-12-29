package com.io.iot.robot.base.presentation.edit

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.io.iot.robot.base.domain.action.ActionPoint
import com.io.iot.robot.base.domain.action.ActionTrack
import com.io.iot.robot.base.domain.action.PointRef
import com.io.iot.robot.base.presentation.actions.pointText
import com.io.iot.robot.base.presentation.actions.text
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.stringResource

/** 1秒の幅の下限。これより狭いと、50 ms の刻みを指で選べない。 */
private val MIN_SECOND = 100.dp

/** 指で触れる大きさ。 */
private val POINT_AREA = 44.dp
private val POINT = 22.dp

/** 5本の帯。時間の位置がそろうように、横の動きを1つにする。 */
@Composable
internal fun Timeline(
    state: EditUiState,
    viewModel: EditViewModel,
    selectedPoint: @Composable (PointRef) -> Unit,
) {
    val definition = state.definition
    val invalid = state.problems.mapNotNullTo(mutableSetOf()) { it.track to it.index }
    val lastPointMs = ActionTrack.entries.maxOf { track -> definition.points(track).maxOfOrNull { it.timeMs } ?: 0 }
    // 縮めてはみ出した点も、見えるようにする
    val lengthMs = maxOf(definition.durationMs, lastPointMs)
    val scroll = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val second = maxOf(MIN_SECOND, (maxWidth - POINT_AREA) * (1000f / lengthMs))
        Column {
            ActionTrack.entries.forEach { track ->
                val points = definition.points(track)
                TrackTitle(track, points.size) { viewModel.addAfterSelected(track) }
                Band(second, lengthMs, definition.durationMs, scroll, { viewModel.add(track, it) }) {
                    points.forEachIndexed { index, point ->
                        val ref = PointRef(track, index)
                        Point(ref, point, second, ref == state.selected, (track to index) in invalid, viewModel)
                    }
                }
                state.selected?.takeIf { it.track == track }?.let { selectedPoint(it) }
            }
        }
    }
}

@Composable
private fun TrackTitle(
    track: ActionTrack,
    count: Int,
    onAdd: () -> Unit,
) {
    val name = stringResource(track.text)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(Res.string.track_title, name, count.toString()),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.weight(1f),
        )
        val description = stringResource(Res.string.track_add_description, name)
        TextButton(onClick = onAdd, modifier = Modifier.semantics { contentDescription = description }) {
            Text(stringResource(Res.string.track_add))
        }
    }
}

@Composable
private fun Band(
    second: Dp,
    lengthMs: Int,
    durationMs: Int,
    scroll: ScrollState,
    onAdd: (timeMs: Double) -> Unit,
    points: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val currentAdd by rememberUpdatedState(onAdd)
    val currentSecond by rememberUpdatedState(second)
    Box(Modifier.fillMaxWidth().horizontalScroll(scroll)) {
        Box(
            Modifier
                .width(second * (lengthMs / 1000f) + POINT_AREA)
                .height(POINT_AREA)
                .drawBehind {
                    val start = POINT_AREA.toPx() / 2
                    val perSecond = second.toPx()
                    drawRect(
                        colors.surfaceVariant,
                        Offset(start, 0f),
                        Size(perSecond * durationMs / 1000f, size.height),
                    )
                    for (tick in 0..lengthMs / 1000) {
                        val x = start + tick * perSecond
                        drawLine(colors.outline, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                    }
                }.pointerInput(Unit) {
                    detectTapGestures(
                        onLongPress = {
                            currentAdd((it.x - POINT_AREA.toPx() / 2) / currentSecond.toPx() * 1000.0)
                        },
                    )
                },
        ) { points() }
    }
}

@Composable
private fun Point(
    ref: PointRef,
    point: ActionPoint,
    second: Dp,
    chosen: Boolean,
    invalid: Boolean,
    viewModel: EditViewModel,
) {
    val colors = MaterialTheme.colorScheme
    val name =
        stringResource(
            if (invalid) Res.string.point_description_invalid else Res.string.point_description,
            stringResource(ref.track.text),
            pointText(point),
        )
    val currentRef by rememberUpdatedState(ref)
    val currentSecond by rememberUpdatedState(second)
    Box(
        Modifier
            .offset(x = second * (point.timeMs / 1000f))
            .zIndex(if (chosen) 1f else 0f)
            .size(POINT_AREA)
            .clickable(onClickLabel = stringResource(Res.string.point_select)) { viewModel.select(ref) }
            .pointerInput(Unit) {
                var movedMs = 0.0
                detectHorizontalDragGestures(
                    onDragStart = {
                        movedMs = 0.0
                        viewModel.startDrag(currentRef)
                    },
                ) { change, amount ->
                    change.consume()
                    movedMs += amount / currentSecond.toPx() * 1000.0
                    viewModel.drag(movedMs)
                }
            }.semantics {
                contentDescription = name
                selected = chosen
            },
        contentAlignment = Alignment.Center,
    ) {
        // 色が見分けられなくても分かるように、不合格の点は形と記号も変える
        val shape = if (invalid) RoundedCornerShape(4.dp) else CircleShape
        Box(
            Modifier
                .size(if (chosen) POINT + 8.dp else POINT)
                .background(if (chosen) colors.primary else colors.secondary, shape)
                .border(if (invalid) 4.dp else 1.dp, if (invalid) colors.error else colors.surface, shape),
            contentAlignment = Alignment.Center,
        ) {
            if (invalid) {
                Text(
                    "!",
                    color = if (chosen) colors.onPrimary else colors.onSecondary,
                    fontWeight = FontWeight.Bold,
                    fontSize = with(LocalDensity.current) { 12.dp.toSp() },
                )
            }
        }
    }
}

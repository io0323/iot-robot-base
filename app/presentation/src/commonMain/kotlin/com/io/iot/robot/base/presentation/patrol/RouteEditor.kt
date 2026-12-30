package com.io.iot.robot.base.presentation.patrol

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.io.iot.robot.base.domain.patrol.RouteHome
import com.io.iot.robot.base.domain.patrol.RouteProblem
import com.io.iot.robot.base.domain.patrol.RouteRule
import com.io.iot.robot.base.domain.patrol.Waypoint
import com.io.iot.robot.base.domain.robot.RobotConstants.Patrol
import com.io.iot.robot.base.presentation.common.Notice
import com.io.iot.robot.base.presentation.common.NumberField
import com.io.iot.robot.base.presentation.common.OptionalNumberField
import com.io.iot.robot.base.presentation.common.QuestionCard
import com.io.iot.robot.base.presentation.common.SectionTitle
import com.io.iot.robot.base.presentation.common.decimal
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs

private val ROW_GAP = 12.dp

@Composable
internal fun RouteEditor(
    state: RouteUiState,
    viewModel: RouteViewModel,
) {
    SectionTitle(stringResource(Res.string.route_title))
    state.failure?.let { Notice(stringResource(it.text), viewModel::dismiss) }
    if (state.conflict) {
        QuestionCard(stringResource(Res.string.route_conflict)) {
            Button(onClick = viewModel::takeTheirs, enabled = !state.saving) {
                Text(stringResource(Res.string.route_reload))
            }
            TextButton(onClick = viewModel::keepMine, enabled = !state.saving) {
                Text(stringResource(Res.string.route_keep))
            }
        }
    }
    if (state.saved == null) {
        Text(stringResource(if (state.loading) Res.string.route_loading else Res.string.route_not_loaded))
    } else {
        SaveBar(state, viewModel)
        HomeRow(state, viewModel)
        Waypoints(state, viewModel)
    }
    OutlinedButton(onClick = viewModel::refresh, enabled = !state.loading && !state.changed) {
        Text(stringResource(Res.string.route_refresh))
    }
}

@Composable
private fun SaveBar(
    state: RouteUiState,
    viewModel: RouteViewModel,
) {
    if (state.problems.isNotEmpty()) {
        Text(
            stringResource(Res.string.route_problems, state.problems.size.toString()),
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    if (state.changed) {
        Text(stringResource(Res.string.route_changed))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = viewModel::save, enabled = state.canSave) {
                Text(stringResource(if (state.saving) Res.string.route_saving else Res.string.route_save))
            }
            TextButton(onClick = viewModel::discard, enabled = !state.saving) {
                Text(stringResource(Res.string.route_discard))
            }
        }
    }
}

@Composable
private fun HomeRow(
    state: RouteUiState,
    viewModel: RouteViewModel,
) {
    val title = stringResource(Res.string.route_home)
    val home = state.editing.home
    if (home == null) {
        Button(onClick = { viewModel.addHome(title) }, enabled = state.canEdit) {
            Text(stringResource(Res.string.route_add_home))
        }
        return
    }
    val opened = state.opened == HOME_ROW
    RowCard(state.problemsOf(HOME_ROW)) { problems ->
        RowTitle(if (home.name == title) title else "$title（${home.name}）")
        if (opened) {
            HomeFields(home, state, problems, viewModel)
        } else {
            Text(stringResource(Res.string.route_marker, home.markerId.toString()))
        }
        RowButton(title, if (opened) Res.string.route_done else Res.string.route_edit, state.canEdit) {
            viewModel.open(HOME_ROW.takeUnless { opened })
        }
    }
}

@Composable
private fun HomeFields(
    home: RouteHome,
    state: RouteUiState,
    problems: Set<RouteRule>,
    viewModel: RouteViewModel,
) {
    Text(stringResource(Res.string.route_home_guide), style = MaterialTheme.typography.bodySmall)
    NameField(home.name, state.canEdit, problems) { name -> viewModel.changeHome { it.copy(name = name) } }
    MarkerField(home.markerId, state.inputRevision, problems) { id ->
        viewModel.changeHome { it.copy(markerId = id) }
    }
}

@Composable
private fun Waypoints(
    state: RouteUiState,
    viewModel: RouteViewModel,
) {
    val waypoints = state.editing.waypoints
    if (waypoints.size > 1) {
        Text(stringResource(Res.string.route_guide), style = MaterialTheme.typography.bodySmall)
    }
    val heights = remember { mutableMapOf<String, Int>() }
    val gap = with(LocalDensity.current) { ROW_GAP.toPx() }
    waypoints.forEachIndexed { index, waypoint ->
        // 並べ替えても、開いている欄と打ちかけの文字を、その地点に残す
        key(waypoint.id) {
            val steps by rememberUpdatedState { moved: Float ->
                stepsFor(moved, index, waypoints.map { (heights[it.id] ?: 0) + gap })
            }
            WaypointRow(index, state, viewModel, { heights[waypoint.id] = it }, { steps(it) })
        }
    }
    if (state.editing.canAdd) {
        val name = stringResource(Res.string.route_new_point, (waypoints.size + 1).toString())
        OutlinedButton(onClick = { viewModel.add(name) }, enabled = state.canEdit) {
            Text(stringResource(Res.string.route_add))
        }
    } else {
        Text(stringResource(Res.string.route_full, Patrol.MAX_WAYPOINTS.toString()))
    }
}

/** 動かした長さから、いくつ先の行へ入れるかを決める。となりの行の半分を越えたら、入れ替える。 */
internal fun stepsFor(
    moved: Float,
    index: Int,
    heights: List<Float>,
): Int {
    val direction = if (moved < 0) -1 else 1
    var left = abs(moved)
    var steps = 0
    while (true) {
        val next = heights.getOrNull(index + direction * (steps + 1)) ?: return direction * steps
        if (left < next / 2) {
            return direction * steps
        }
        left -= next
        steps++
    }
}

@Composable
private fun WaypointRow(
    index: Int,
    state: RouteUiState,
    viewModel: RouteViewModel,
    onHeight: (Int) -> Unit,
    stepsOf: (Float) -> Int,
) {
    val waypoint = state.editing.waypoints[index]
    val name = waypoint.name.ifBlank { stringResource(Res.string.route_no_name) }
    val opened = state.opened == waypoint.id
    var moved by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    val currentSteps by rememberUpdatedState(stepsOf)
    val drag =
        Modifier.pointerInput(waypoint.id) {
            // 放すまでは順番を変えない。途中で OS に取り上げられたら、元のままにする
            detectDragGesturesAfterLongPress(
                onDragStart = { dragging = true },
                onDragEnd = {
                    viewModel.move(waypoint.id, currentSteps(moved))
                    dragging = false
                    moved = 0f
                },
                onDragCancel = {
                    dragging = false
                    moved = 0f
                },
            ) { change, amount ->
                change.consume()
                moved += amount.y
            }
        }
    RowCard(
        state.problemsOf(waypoint.id),
        Modifier
            .onSizeChanged { onHeight(it.height) }
            .zIndex(if (dragging) 1f else 0f)
            .graphicsLayer { translationY = moved }
            .alpha(if (dragging) DRAGGED_ALPHA else 1f),
    ) { problems ->
        val number = index + 1 + if (dragging) stepsOf(moved) else 0
        RowTitle(stringResource(Res.string.route_row, number.toString(), name), drag)
        if (opened) {
            WaypointFields(waypoint, state, problems, viewModel)
        } else {
            Summary(waypoint, state, drag)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            RowButton(name, if (opened) Res.string.route_done else Res.string.route_edit, state.canEdit) {
                viewModel.open(waypoint.id.takeUnless { opened })
            }
            RowButton(name, Res.string.route_up, state.canEdit && index > 0) { viewModel.move(waypoint.id, -1) }
            RowButton(name, Res.string.route_down, state.canEdit && index < state.editing.waypoints.lastIndex) {
                viewModel.move(waypoint.id, 1)
            }
            RowButton(name, Res.string.route_remove, state.canEdit) { viewModel.remove(waypoint.id) }
        }
    }
}

private const val DRAGGED_ALPHA = 0.85f

@Composable
private fun Summary(
    waypoint: Waypoint,
    state: RouteUiState,
    modifier: Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        Text(stringResource(Res.string.route_marker, waypoint.markerId.toString()))
        val temp = waypoint.tempMin to waypoint.tempMax
        if (temp != null to null) {
            Text(stringResource(Res.string.route_temp, limit(temp.first), limit(temp.second)))
        }
        val humid = waypoint.humidMin to waypoint.humidMax
        if (humid != null to null) {
            Text(stringResource(Res.string.route_humid, limit(humid.first), limit(humid.second)))
        }
        Text(stringResource(Res.string.route_warning, warningName(waypoint, state)))
    }
}

private fun limit(value: Double?) = value?.let(::decimal).orEmpty()

@Composable
private fun warningName(
    waypoint: Waypoint,
    state: RouteUiState,
): String {
    val found = state.actions?.firstOrNull { it.definition.id == waypoint.warnActionId }
    return when {
        found != null -> found.definition.name
        state.actions == null -> waypoint.warnActionId
        else -> stringResource(Res.string.route_warning_gone)
    }
}

@Composable
private fun WaypointFields(
    waypoint: Waypoint,
    state: RouteUiState,
    problems: Set<RouteRule>,
    viewModel: RouteViewModel,
) {
    fun change(change: (Waypoint) -> Waypoint) = viewModel.change(waypoint.id, change)
    val revision = state.inputRevision
    NameField(waypoint.name, state.canEdit, problems) { name -> change { it.copy(name = name) } }
    MarkerField(waypoint.markerId, revision, problems) { id -> change { it.copy(markerId = id) } }
    Text(stringResource(Res.string.route_limit_guide), style = MaterialTheme.typography.bodySmall)
    val badTemp = RouteRule.TEMP_ORDER in problems
    OptionalNumberField(stringResource(Res.string.route_temp_min), waypoint.tempMin, revision, badTemp) { value ->
        change { it.copy(tempMin = value) }
    }
    OptionalNumberField(stringResource(Res.string.route_temp_max), waypoint.tempMax, revision, badTemp) { value ->
        change { it.copy(tempMax = value) }
    }
    val badHumid = RouteRule.HUMID_ORDER in problems
    OptionalNumberField(stringResource(Res.string.route_humid_min), waypoint.humidMin, revision, badHumid) { value ->
        change { it.copy(humidMin = value) }
    }
    OptionalNumberField(stringResource(Res.string.route_humid_max), waypoint.humidMax, revision, badHumid) { value ->
        change { it.copy(humidMax = value) }
    }
    Text(stringResource(Res.string.route_warning_title))
    if (state.actions == null) {
        Text(stringResource(Res.string.route_warning_unread), style = MaterialTheme.typography.bodySmall)
    }
    // 選ぶ一覧を別の窓で開くと、緊急停止ボタンを覆うことがあるので、並べて出す
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        state.warnings.forEach { action ->
            FilterChip(
                selected = action.definition.id == waypoint.warnActionId,
                onClick = { change { it.copy(warnActionId = action.definition.id) } },
                label = { Text(action.definition.name) },
                enabled = state.canEdit,
            )
        }
    }
}

@Composable
private fun NameField(
    name: String,
    enabled: Boolean,
    problems: Set<RouteRule>,
    onChange: (String) -> Unit,
) = OutlinedTextField(
    value = name,
    onValueChange = onChange,
    label = { Text(stringResource(Res.string.route_name)) },
    isError = RouteRule.NAME_LENGTH in problems || RouteRule.NAME_CHARACTERS in problems,
    enabled = enabled,
    singleLine = true,
    modifier = Modifier.fillMaxWidth(),
)

@Composable
private fun MarkerField(
    markerId: Int,
    revision: Int,
    problems: Set<RouteRule>,
    onChange: (Int) -> Unit,
) = NumberField(
    label = stringResource(Res.string.route_marker_field),
    value = markerId.toDouble(),
    step = 1.0,
    revision = revision,
    isError = RouteRule.MARKER_RANGE in problems || RouteRule.MARKER_USED_TWICE in problems,
    whole = true,
) { value, _ -> onChange(value.toInt()) }

/** 不合格の行は、色だけでなく、太い枠と文でも示す。 */
@Composable
private fun RowCard(
    problems: List<RouteProblem>,
    modifier: Modifier = Modifier,
    content: @Composable (Set<RouteRule>) -> Unit,
) {
    val border = if (problems.isEmpty()) null else BorderStroke(3.dp, MaterialTheme.colorScheme.error)
    Card(modifier.fillMaxWidth(), border = border) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), Arrangement.spacedBy(4.dp)) {
            problems.forEach { Text(ruleText(it.rule), color = MaterialTheme.colorScheme.error) }
            content(problems.mapTo(mutableSetOf()) { it.rule })
        }
    }
}

@Composable
private fun RowTitle(
    text: String,
    modifier: Modifier = Modifier,
) = Text(
    text,
    style = MaterialTheme.typography.titleMedium,
    modifier = modifier.fillMaxWidth().padding(vertical = 4.dp).semantics { heading() },
)

/** 同じ名前のボタンが並ぶので、読み上げではどの行のものかも伝える。 */
@Composable
private fun RowButton(
    row: String,
    label: StringResource,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val text = stringResource(label)
    val description = stringResource(Res.string.action_button_description, row, text)
    TextButton(onClick, Modifier.semantics { contentDescription = description }, enabled) { Text(text) }
}

package com.io.iot.robot.base.presentation.edit

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.domain.action.ActionPoint
import com.io.iot.robot.base.domain.action.ActionProblem
import com.io.iot.robot.base.domain.action.ActionRule
import com.io.iot.robot.base.domain.action.EyePattern
import com.io.iot.robot.base.domain.action.PointRef
import com.io.iot.robot.base.domain.action.SoundClip
import com.io.iot.robot.base.presentation.actions.problemText
import com.io.iot.robot.base.presentation.actions.text
import com.io.iot.robot.base.presentation.common.NumberField
import com.io.iot.robot.base.presentation.common.QuestionCard
import com.io.iot.robot.base.presentation.common.STOP_BUTTON_AREA
import com.io.iot.robot.base.presentation.common.SectionTitle
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.stringResource

private const val TIME_STEP = 0.05
private const val DURATION_STEP = 0.1
private const val ANGLE_STEP = 5.0
private const val LINEAR_STEP = 0.05
private const val ANGULAR_STEP = 0.1

@Composable
internal fun EditScreen(
    state: EditUiState,
    viewModel: EditViewModel,
) {
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp), Arrangement.spacedBy(8.dp)) {
        FlowRow(
            // 右上は、緊急停止ボタンのために空ける
            Modifier.padding(top = 8.dp, end = STOP_BUTTON_AREA).heightIn(min = STOP_BUTTON_AREA - 8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.previewing) {
                TextButton(
                    onClick = { viewModel.setPreviewing(false) },
                ) { Text(stringResource(Res.string.preview_close)) }
            } else {
                TextButton(onClick = viewModel::requestClose, enabled = !state.saving) {
                    Text(stringResource(Res.string.close))
                }
                TextButton(onClick = viewModel::undo, enabled = state.history.canUndo && !state.saving) {
                    Text(stringResource(Res.string.edit_undo))
                }
                Button(onClick = viewModel::save, enabled = state.canSave) {
                    Text(stringResource(if (state.saving) Res.string.edit_saving else Res.string.edit_save))
                }
            }
        }
        if (state.confirmingClose) {
            CloseQuestion(viewModel)
        } else if (state.conflict) {
            ConflictQuestion(viewModel, enabled = !state.saving)
        }
        state.failure?.let {
            Text(
                stringResource(it.text),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (state.previewing) {
            Preview(state.definition, Modifier.weight(1f))
        } else {
            // 編集する場所を動かしても、不合格の理由が見えるようにする
            if (state.problems.isNotEmpty()) {
                Problems(state.problems, viewModel::select)
            }
            Editor(state, viewModel, Modifier.weight(1f))
        }
    }
}

@Composable
private fun CloseQuestion(viewModel: EditViewModel) {
    QuestionCard(stringResource(Res.string.edit_close_question)) {
        Button(onClick = viewModel::continueEditing) { Text(stringResource(Res.string.edit_continue)) }
        TextButton(onClick = viewModel::keepAndClose) { Text(stringResource(Res.string.edit_keep)) }
        TextButton(onClick = viewModel::discard) { Text(stringResource(Res.string.edit_discard)) }
    }
}

@Composable
private fun ConflictQuestion(
    viewModel: EditViewModel,
    enabled: Boolean,
) {
    val suffix = stringResource(Res.string.action_copy_suffix)
    QuestionCard(stringResource(Res.string.edit_conflict_question)) {
        Button(onClick = viewModel::reload, enabled = enabled) { Text(stringResource(Res.string.edit_reload)) }
        TextButton(onClick = { viewModel.saveCopy(suffix) }, enabled = enabled) {
            Text(stringResource(Res.string.edit_save_copy))
        }
    }
}

/** 件数が多くても編集する場所を残すため、最初の1件だけを出し、直すたびに次を出す。 */
@Composable
private fun Problems(
    problems: List<ActionProblem>,
    onSelect: (PointRef?) -> Unit,
) {
    val first = problems.first()
    val track = first.track
    val index = first.index
    val select =
        if (track != null && index != null) {
            Modifier.clickable(
                onClickLabel = stringResource(Res.string.point_select),
                role = Role.Button,
            ) { onSelect(PointRef(track, index)) }
        } else {
            Modifier
        }
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(select.fillMaxWidth().padding(12.dp)) {
            Text(problemText(first), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (problems.size > 1) {
                Text(
                    stringResource(Res.string.edit_more_problems, (problems.size - 1).toString()),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun Editor(
    state: EditUiState,
    viewModel: EditViewModel,
    modifier: Modifier,
) {
    val definition = state.definition
    val rules = state.problems.map { it.rule }
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
        Arrangement.spacedBy(12.dp),
    ) {
        OutlinedTextField(
            value = definition.name,
            onValueChange = viewModel::setName,
            label = { Text(stringResource(Res.string.edit_name)) },
            isError = ActionRule.NAME_LENGTH in rules || ActionRule.NAME_CHARACTERS in rules,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        NumberField(
            label = stringResource(Res.string.edit_duration),
            value = definition.durationMs / 1000.0,
            step = DURATION_STEP,
            revision = state.revision,
            isError = ActionRule.DURATION_RANGE in rules,
        ) { value, typed -> viewModel.setDuration(value * 1000, typed) }
        Text(stringResource(Res.string.edit_guide), style = MaterialTheme.typography.bodySmall)
        // 帯を見ながら変えられるように、選んだ点の欄は、その帯のすぐ下に置く
        Timeline(state, viewModel) { SelectedPoint(state, it, viewModel) }
        OutlinedButton(onClick = { viewModel.setPreviewing(true) }, enabled = state.problems.isEmpty()) {
            Text(stringResource(Res.string.preview_open))
        }
        if (definition.drives) {
            Text(stringResource(Res.string.action_drives), color = MaterialTheme.colorScheme.error)
        }
    }
}

/** ドラッグができなくても、時刻と値を数字で変えられるようにする。 */
@Composable
private fun SelectedPoint(
    state: EditUiState,
    selected: PointRef,
    viewModel: EditViewModel,
) {
    val points = state.definition.points(selected.track)
    val point = points.getOrNull(selected.index) ?: return
    val problems = state.problems.filter { it.track == selected.track && it.index == selected.index }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), Arrangement.spacedBy(8.dp)) {
            val track = stringResource(selected.track.text)
            SectionTitle(
                stringResource(Res.string.point_title, track, (selected.index + 1).toString(), points.size.toString()),
            )
            // 最初の1件は、上にいつも出ている
            val others = problems.filter { it != state.problems.first() }
            others.forEach { Text(problemText(it), color = MaterialTheme.colorScheme.error) }
            NumberField(
                label = stringResource(Res.string.point_time),
                value = point.timeMs / 1000.0,
                step = TIME_STEP,
                revision = state.revision,
                isError = problems.any { it.path.endsWith("]") || it.path.endsWith(".t") },
            ) { value, typed -> viewModel.setTime(value * 1000, typed) }
            Values(point, state.revision, problems.mapTo(mutableSetOf()) { it.rule }, viewModel)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = { viewModel.select(selected.copy(index = selected.index - 1)) },
                    enabled = selected.index > 0,
                ) { Text(stringResource(Res.string.point_previous)) }
                TextButton(
                    onClick = { viewModel.select(selected.copy(index = selected.index + 1)) },
                    enabled = selected.index < points.lastIndex,
                ) { Text(stringResource(Res.string.point_next)) }
                TextButton(onClick = viewModel::removeSelected) { Text(stringResource(Res.string.point_remove)) }
            }
        }
    }
}

@Composable
private fun Values(
    point: ActionPoint,
    revision: Int,
    rules: Set<ActionRule>,
    viewModel: EditViewModel,
) {
    when (point) {
        is ActionPoint.Head -> {
            NumberField(
                label = stringResource(Res.string.point_angle),
                value = point.deg,
                step = ANGLE_STEP,
                revision = revision,
                signed = true,
                isError = rules.any { it in setOf(ActionRule.PAN_RANGE, ActionRule.TILT_RANGE, ActionRule.HEAD_SPEED) },
            ) { value, typed -> viewModel.setValue(point.copy(deg = value), typed) }
        }

        is ActionPoint.Drive -> {
            NumberField(
                label = stringResource(Res.string.point_linear),
                value = point.linearMps,
                step = LINEAR_STEP,
                revision = revision,
                signed = true,
                isError = ActionRule.LINEAR_RANGE in rules || ActionRule.LAST_DRIVE in rules,
            ) { value, typed -> viewModel.setValue(point.copy(linearMps = value), typed) }
            NumberField(
                label = stringResource(Res.string.point_angular),
                value = point.angularRps,
                step = ANGULAR_STEP,
                revision = revision,
                signed = true,
                isError = ActionRule.ANGULAR_RANGE in rules || ActionRule.LAST_DRIVE in rules,
            ) { value, typed -> viewModel.setValue(point.copy(angularRps = value), typed) }
        }

        is ActionPoint.Eyes -> {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EyePattern.entries.forEach { pattern ->
                    Choice(stringResource(pattern.text), pattern == point.pattern) {
                        viewModel.setValue(point.copy(pattern = pattern), typed = false)
                    }
                }
            }
        }

        is ActionPoint.Sound -> {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SoundClip.entries.forEach { clip ->
                    Choice(stringResource(clip.text), clip == point.clip) {
                        viewModel.setValue(point.copy(clip = clip), typed = false)
                    }
                }
            }
        }
    }
}

@Composable
private fun Choice(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) = FilterChip(selected, onClick, label = { Text(text) })

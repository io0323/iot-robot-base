package com.io.iot.robot.base.presentation.actions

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.presentation.common.Notice
import com.io.iot.robot.base.presentation.common.QuestionCard
import com.io.iot.robot.base.presentation.common.RobotTab
import com.io.iot.robot.base.presentation.common.RobotTabs
import com.io.iot.robot.base.presentation.common.STOP_BUTTON_AREA
import com.io.iot.robot.base.presentation.common.SectionTitle
import com.io.iot.robot.base.presentation.common.seconds
import com.io.iot.robot.base.presentation.drive.ConnectionMessage
import com.io.iot.robot.base.presentation.drive.DriveIntent
import com.io.iot.robot.base.presentation.drive.DriveUiState
import com.io.iot.robot.base.presentation.drive.SafetyPanel
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun ActionsScreen(
    state: ActionsUiState,
    viewModel: ActionsViewModel,
    /** 停止の理由と「確認しました」は、操縦の画面と同じものを出す。 */
    drive: DriveUiState,
    onDrive: (DriveIntent) -> Unit,
    onTab: (RobotTab) -> Unit,
    onEdit: (ActionItem) -> Unit,
    onDuplicate: (ActionItem) -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp), Arrangement.spacedBy(8.dp)) {
        FlowRow(
            // 右上は、緊急停止ボタンのために空ける
            Modifier.padding(top = 8.dp, end = STOP_BUTTON_AREA).heightIn(min = STOP_BUTTON_AREA - 8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) { RobotTabs(RobotTab.ACTIONS, onTab) }
        // 一覧を下へ動かしても「止める」が隠れないように、動かない場所に置く
        if (state.active) {
            Playing(state, viewModel::stop)
        }
        // 下の方のアクションを再生していても、止まった理由と終わり方が見えるように、案内が出たら先頭へ戻す
        val scroll = rememberScrollState()
        val connected = state.connection is ConnectionState.Connected
        LaunchedEffect(connected, state.status?.safety, state.ended, state.failure, drive.notice) {
            scroll.animateScrollTo(0)
        }
        Column(
            Modifier.weight(1f).verticalScroll(scroll).padding(bottom = 24.dp),
            Arrangement.spacedBy(12.dp),
        ) {
            ConnectionMessage(state.connection)
            state.ended?.let { Notice(endedText(it), viewModel::dismiss) }
            state.failure?.let { Notice(stringResource(it.text), viewModel::dismiss) }
            drive.notice?.let { Notice(it) { onDrive(DriveIntent.DismissNotice) } }
            SafetyPanel(drive, onDrive)
            Actions(state, viewModel, onEdit, onDuplicate)
        }
    }
}

@Composable
private fun endedText(ended: EndedAction): String =
    stringResource(Res.string.action_ended, ended.name, stringResource(ended.ending.text))

@Composable
private fun Playing(
    state: ActionsUiState,
    onStop: () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        FlowRow(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            val name = state.playing
            val message =
                when {
                    name == null && !state.canStop -> stringResource(Res.string.action_other_playing)
                    name == null -> stringResource(Res.string.action_unnamed_playing)
                    state.starting -> stringResource(Res.string.action_starting, name)
                    else -> stringResource(Res.string.action_playing, name)
                }
            Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (state.canStop) {
                Button(onClick = onStop, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(Res.string.action_stop))
                }
            }
        }
    }
}

@Composable
private fun Actions(
    state: ActionsUiState,
    viewModel: ActionsViewModel,
    onEdit: (ActionItem) -> Unit,
    onDuplicate: (ActionItem) -> Unit,
) {
    val (builtin, own) = state.items.partition { it.builtin }
    val item: @Composable (ActionItem) -> Unit = {
        ActionCard(it, state, viewModel, { onEdit(it) }, { onDuplicate(it) })
    }
    if (state.loading && state.items.isEmpty()) {
        Text(stringResource(Res.string.actions_loading))
    }
    if (builtin.isNotEmpty()) {
        SectionTitle(stringResource(Res.string.actions_builtin))
        builtin.forEach { item(it) }
    }
    SectionTitle(stringResource(Res.string.actions_own))
    if (own.isEmpty()) {
        Text(stringResource(Res.string.actions_no_own))
    }
    own.forEach { item(it) }
    if (state.unreadable > 0) {
        Text(stringResource(Res.string.actions_unreadable, state.unreadable.toString()))
    }
    OutlinedButton(onClick = viewModel::refresh, enabled = !state.loading) {
        Text(stringResource(Res.string.actions_refresh))
    }
}

@Composable
private fun ActionCard(
    item: ActionItem,
    state: ActionsUiState,
    viewModel: ActionsViewModel,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
) {
    val definition = item.saved?.definition ?: item.definition
    val name = item.definition.name.ifBlank { stringResource(Res.string.action_no_name) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), Arrangement.spacedBy(4.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            Text(
                stringResource(Res.string.action_duration, seconds(definition.durationMs)),
                style = MaterialTheme.typography.bodySmall,
            )
            if (definition.drives) {
                Text(stringResource(Res.string.action_drives), color = MaterialTheme.colorScheme.error)
            }
            if (item.saved == null) {
                Text(stringResource(Res.string.action_not_on_robot))
            } else if (item.draft != null) {
                Text(stringResource(Res.string.action_has_draft))
            }
            if (state.confirmingDelete == definition.id) {
                DeleteQuestion(name, state.deleting, { viewModel.delete(item) }, { viewModel.askDelete(null) })
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item.saved?.let { saved ->
                        val label = stringResource(Res.string.action_play)
                        val description = stringResource(Res.string.action_button_description, name, label)
                        Button(
                            onClick = { viewModel.play(saved.definition) },
                            enabled = state.canPlay,
                            modifier = Modifier.semantics { contentDescription = description },
                        ) { Text(label) }
                    }
                    // 走らせたまま編集へ移ると、再生が途中で止まる
                    val enabled = !state.active && !state.deleting
                    if (!item.builtin) {
                        ItemButton(name, stringResource(Res.string.action_edit), enabled, onEdit)
                    }
                    ItemButton(name, stringResource(Res.string.action_duplicate), enabled, onDuplicate)
                    if (!item.builtin) {
                        ItemButton(name, stringResource(Res.string.action_delete), enabled) {
                            viewModel.askDelete(definition.id)
                        }
                    }
                }
            }
        }
    }
}

/** 同じ名前のボタンが並ぶので、読み上げではどのアクションのものかも伝える。 */
@Composable
private fun ItemButton(
    name: String,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val description = stringResource(Res.string.action_button_description, name, label)
    TextButton(onClick, Modifier.semantics { contentDescription = description }, enabled) { Text(label) }
}

@Composable
private fun DeleteQuestion(
    name: String,
    deleting: Boolean,
    onDelete: () -> Unit,
    onCancel: () -> Unit,
) {
    QuestionCard(stringResource(Res.string.action_delete_question, name)) {
        Button(onClick = onDelete, enabled = !deleting) { Text(stringResource(Res.string.action_delete_confirm)) }
        TextButton(onClick = onCancel, enabled = !deleting) { Text(stringResource(Res.string.action_delete_cancel)) }
    }
}

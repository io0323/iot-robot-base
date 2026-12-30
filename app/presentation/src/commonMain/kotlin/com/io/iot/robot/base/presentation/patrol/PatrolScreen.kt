package com.io.iot.robot.base.presentation.patrol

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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.domain.patrol.PatrolBlock
import com.io.iot.robot.base.domain.patrol.patrolBlock
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.presentation.common.Notice
import com.io.iot.robot.base.presentation.common.QuestionCard
import com.io.iot.robot.base.presentation.common.RobotTab
import com.io.iot.robot.base.presentation.common.RobotTabBar
import com.io.iot.robot.base.presentation.common.text
import com.io.iot.robot.base.presentation.drive.ConnectionMessage
import com.io.iot.robot.base.presentation.drive.DriveIntent
import com.io.iot.robot.base.presentation.drive.DriveUiState
import com.io.iot.robot.base.presentation.drive.SafetyPanel
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun PatrolScreen(
    state: PatrolUiState,
    viewModel: PatrolViewModel,
    route: RouteUiState,
    routes: RouteViewModel,
    /** 停止の理由と「確認しました」は、操縦の画面と同じものを出す。 */
    drive: DriveUiState,
    onDrive: (DriveIntent) -> Unit,
    onTab: (RobotTab) -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp), Arrangement.spacedBy(8.dp)) {
        RobotTabBar(RobotTab.PATROL, onTab)
        // ルートを下へ動かしても「中止」が隠れないように、動かない場所に置く
        if (state.patrolling) {
            Progress(state, viewModel::stop)
        }
        val scroll = rememberScrollState()
        val connected = state.connection is ConnectionState.Connected
        // 下の方の地点を見ていても、止まった理由と結果が見えるように、案内が出たら先頭へ戻す
        val news = listOf(state.failure, state.ended, state.confirmingChanges, state.routeReplaced, drive.notice)
        LaunchedEffect(connected, state.status?.safety, news) { scroll.animateScrollTo(0) }
        Column(
            Modifier.weight(1f).verticalScroll(scroll).padding(bottom = 24.dp),
            Arrangement.spacedBy(12.dp),
        ) {
            ConnectionMessage(state.connection)
            state.failure?.let { Notice(stringResource(it.text), viewModel::dismiss) }
            if (state.routeReplaced) {
                Notice(stringResource(Res.string.patrol_route_replaced), viewModel::dismiss)
            }
            drive.notice?.let { Notice(it) { onDrive(DriveIntent.DismissNotice) } }
            SafetyPanel(drive, onDrive)
            state.ended?.let { Ended(it, viewModel) }
            if (!state.patrolling) {
                Start(state, viewModel, route, routes)
            }
            RouteEditor(route, routes)
        }
    }
}

@Composable
private fun Progress(
    state: PatrolUiState,
    onStop: () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    progressText(state.progress),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                Button(
                    onClick = onStop,
                    enabled = state.fresh && !state.stopping,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(stringResource(if (state.stopping) Res.string.patrol_stopping else Res.string.patrol_stop)) }
            }
            val note =
                when {
                    !state.fresh -> Res.string.patrol_old_progress
                    state.otherControls -> Res.string.patrol_other_controls
                    else -> Res.string.patrol_continues
                }
            Text(stringResource(note), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Start(
    state: PatrolUiState,
    viewModel: PatrolViewModel,
    route: RouteUiState,
    routes: RouteViewModel,
) {
    // 聞いている間に保存されたら、案内を消す
    if (state.confirmingChanges && route.changed) {
        QuestionCard(stringResource(Res.string.patrol_changes_question)) {
            Button(
                onClick = {
                    viewModel.answerChanges()
                    routes.save()
                },
                enabled = route.canSave,
            ) { Text(stringResource(Res.string.patrol_changes_save)) }
            TextButton(
                onClick = {
                    viewModel.answerChanges()
                    routes.discard()
                },
                enabled = !route.saving,
            ) { Text(stringResource(Res.string.patrol_changes_discard)) }
            TextButton(onClick = viewModel::answerChanges) { Text(stringResource(Res.string.patrol_changes_cancel)) }
        }
        return
    }
    val block = patrolBlock(state.status.takeIf { state.fresh }, route.saved)
    val guide =
        when {
            block == null -> Res.string.patrol_caution

            // 読めていないだけなのに、登録していないと思わせない
            block == PatrolBlock.ROUTE && route.saved == null -> Res.string.route_not_loaded

            else -> block.text
        }
    Text(stringResource(guide))
    Button(
        onClick = viewModel::start,
        enabled = block == null && !state.starting && !route.saving,
        modifier = Modifier.heightIn(min = 56.dp),
    ) { Text(stringResource(if (state.starting) Res.string.patrol_starting else Res.string.patrol_start)) }
}

@Composable
private fun Ended(
    ended: EndedPatrol,
    viewModel: PatrolViewModel,
) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(4.dp)) {
            val run = ended.details?.run
            val title =
                when {
                    ended.error != null -> Res.string.result_failed

                    run == null -> Res.string.result_reading

                    // 終わったのに記録がない。端末の側で「巡回しています」と見せない
                    run.result == null -> Res.string.result_unknown

                    else -> run.result.text
                }
            Text(
                stringResource(title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
            )
            // 人が確認すると、本体からは理由が消える
            ended.reasons.forEach { Text(stringResource(it.text.title)) }
            if (run?.earlyReturn == true) {
                Text(stringResource(Res.string.result_early_return))
            }
            if (ended.lacksVisits) {
                Text(stringResource(Res.string.result_not_saved), color = MaterialTheme.colorScheme.error)
            }
            ended.details?.visits.orEmpty().filterNot { it.reached }.forEach {
                Text(stringResource(Res.string.visit_missed, it.waypointName, stringResource(it.reason.text)))
            }
            ended.error?.let { Text(stringResource(it.text)) }
            FlowRow {
                if (ended.error != null) {
                    TextButton(onClick = viewModel::readAgain) { Text(stringResource(Res.string.result_read_again)) }
                }
                TextButton(onClick = viewModel::dismissEnded) { Text(stringResource(Res.string.close)) }
            }
        }
    }
}

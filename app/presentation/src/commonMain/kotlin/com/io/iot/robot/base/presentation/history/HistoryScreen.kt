package com.io.iot.robot.base.presentation.history

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.domain.patrol.CachedRun
import com.io.iot.robot.base.domain.patrol.PatrolRun
import com.io.iot.robot.base.domain.patrol.PatrolVisit
import com.io.iot.robot.base.presentation.common.Notice
import com.io.iot.robot.base.presentation.common.RobotTab
import com.io.iot.robot.base.presentation.common.RobotTabBar
import com.io.iot.robot.base.presentation.common.SectionTitle
import com.io.iot.robot.base.presentation.common.dateTime
import com.io.iot.robot.base.presentation.common.oneDecimal
import com.io.iot.robot.base.presentation.common.text
import com.io.iot.robot.base.presentation.patrol.text
import com.io.iot.robot.base.presentation.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.decodeToImageBitmap
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun HistoryScreen(
    state: HistoryUiState,
    viewModel: HistoryViewModel,
    /** 本体につないでいる間だけ true。切断中は、取り込んだ分だけを見せる。 */
    connected: Boolean,
    /** 接続の画面から開いたときは null。タブの代わりに「戻る」を出す。 */
    onTab: ((RobotTab) -> Unit)?,
    onBack: () -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp), Arrangement.spacedBy(8.dp)) {
        if (onTab != null) {
            RobotTabBar(RobotTab.HISTORY, onTab)
        } else {
            Text(
                state.robot?.name.orEmpty(),
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.padding(top = 16.dp).semantics { heading() },
            )
        }
        if (state.openedId != null) {
            RunDetail(state, viewModel, Modifier.weight(1f))
        } else {
            RunList(state, viewModel, connected, Modifier.weight(1f))
            if (onTab == null) {
                TextButton(onClick = onBack) { Text(stringResource(Res.string.back)) }
            }
        }
    }
}

@Composable
private fun RunList(
    state: HistoryUiState,
    viewModel: HistoryViewModel,
    connected: Boolean,
    modifier: Modifier,
) {
    LazyColumn(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                SyncState(state, viewModel, connected)
            }
        }
        items(state.history.runs, key = { it.details.run.id }) { cached ->
            RunCard(cached) { viewModel.openRun(cached.details.run.id) }
        }
    }
}

@Composable
private fun SyncState(
    state: HistoryUiState,
    viewModel: HistoryViewModel,
    connected: Boolean,
) {
    if (!connected) {
        Text(stringResource(Res.string.history_offline))
    }
    state.history.syncedAtMs?.let { Text(stringResource(Res.string.history_synced, dateTime(it))) }
    state.failure?.let {
        Notice(stringResource(Res.string.history_failed) + "\n" + stringResource(it.text), viewModel::dismiss)
    }
    val left = state.photosLeft
    when {
        !state.syncing -> {}

        left == null -> {
            Text(stringResource(Res.string.history_syncing))
        }

        else -> {
            Text(stringResource(Res.string.history_photos_left, left.toString()))
        }
    }
    if (connected) {
        OutlinedButton(onClick = { state.robot?.let(viewModel::sync) }, enabled = !state.syncing) {
            Text(stringResource(Res.string.history_refresh))
        }
    }
    if (state.history.runs.isEmpty() && !state.syncing) {
        val neverRead = state.history.syncedAtMs == null
        Text(stringResource(if (neverRead) Res.string.history_empty_offline else Res.string.history_empty))
    }
}

@Composable
private fun RunCard(
    cached: CachedRun,
    onOpen: () -> Unit,
) {
    val run = cached.details.run
    val date = dateTime(run.startedAtMs)
    val description = stringResource(Res.string.history_open_run, date)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), Arrangement.spacedBy(4.dp)) {
            RunSummary(run, date, cached.details.lacksVisits())
            TextButton(onOpen, Modifier.semantics { contentDescription = description }) {
                Text(stringResource(Res.string.history_open))
            }
        }
    }
}

@Composable
private fun RunSummary(
    run: PatrolRun,
    date: String,
    lacksVisits: Boolean,
) {
    SectionTitle(date)
    if (!run.clockSynced) {
        Text(stringResource(Res.string.history_unsynced_clock), color = MaterialTheme.colorScheme.error)
    }
    Text(stringResource(run.result.text))
    if (run.earlyReturn) {
        Text(stringResource(Res.string.result_early_return))
    }
    if (lacksVisits) {
        Text(stringResource(Res.string.result_not_saved), color = MaterialTheme.colorScheme.error)
    }
    run.durationMs?.let {
        val seconds = it / 1000
        val (minutes, rest) = (seconds / 60).toString() to (seconds % 60).toString()
        Text(stringResource(Res.string.history_duration, minutes, rest), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun RunDetail(
    state: HistoryUiState,
    viewModel: HistoryViewModel,
    modifier: Modifier,
) {
    OutlinedButton(onClick = viewModel::closeRun) { Text(stringResource(Res.string.history_close)) }
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
        Arrangement.spacedBy(12.dp),
    ) {
        val opened = state.opened
        if (opened == null) {
            Text(stringResource(Res.string.history_gone), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            return@Column
        }
        val run = opened.details.run
        RunSummary(run, dateTime(run.startedAtMs), opened.details.lacksVisits())
        if (opened.details.visits.isEmpty()) {
            Text(stringResource(Res.string.history_no_visits))
        }
        opened.details.visits.sortedBy { it.seq }.forEach { visit ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), Arrangement.spacedBy(4.dp)) {
                    Visit(visit, visit.photoId in opened.photoIds, state.photos[visit.photoId])
                }
            }
        }
    }
}

@Composable
private fun Visit(
    visit: PatrolVisit,
    hasPhoto: Boolean,
    jpeg: ByteArray?,
) {
    SectionTitle(stringResource(Res.string.route_row, (visit.seq + 1).toString(), visit.waypointName))
    if (!visit.reached) {
        Text(stringResource(Res.string.visit_missed_only, stringResource(visit.reason.text)))
        // 着けなかった地点では、測ることも撮ることもない
        return
    }
    Text(stringResource(Res.string.visit_reached))
    val temp = visit.tempC?.let { stringResource(Res.string.visit_temp, oneDecimal(it)) }
    Text(temp ?: stringResource(Res.string.visit_no_temp))
    val humid = visit.humidPct?.let { stringResource(Res.string.visit_humid, oneDecimal(it)) }
    Text(humid ?: stringResource(Res.string.visit_no_humid))
    if (visit.abnormal) {
        Text(stringResource(Res.string.visit_abnormal), color = MaterialTheme.colorScheme.error)
    }
    when {
        visit.photoId == null -> Text(stringResource(Res.string.visit_no_photo))
        !hasPhoto -> Text(stringResource(Res.string.visit_photo_missing))
        jpeg != null -> Photo(jpeg, stringResource(Res.string.visit_photo, visit.waypointName))
    }
}

@Composable
private fun Photo(
    jpeg: ByteArray,
    description: String,
) {
    // 大きな写真を読む間、画面と緊急停止ボタンを固まらせない
    val decoded by produceState<Result<ImageBitmap>?>(null, jpeg) {
        value = withContext(Dispatchers.Default) { runCatching { jpeg.decodeToImageBitmap() } }
    }
    decoded?.fold(
        { Image(it, description, Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth) },
        { Text(stringResource(Res.string.visit_photo_broken)) },
    )
}

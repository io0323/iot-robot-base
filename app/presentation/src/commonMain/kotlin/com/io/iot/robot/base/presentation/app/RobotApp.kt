package com.io.iot.robot.base.presentation.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.presentation.actions.ActionsScreen
import com.io.iot.robot.base.presentation.common.DeviceEffects
import com.io.iot.robot.base.presentation.common.DisconnectQuestion
import com.io.iot.robot.base.presentation.common.EmergencyStopButton
import com.io.iot.robot.base.presentation.common.EmergencyStopNotice
import com.io.iot.robot.base.presentation.common.PairingInputs
import com.io.iot.robot.base.presentation.connect.ConnectScreen
import com.io.iot.robot.base.presentation.drive.DriveScreen
import com.io.iot.robot.base.presentation.edit.EditScreen
import com.io.iot.robot.base.presentation.history.HistoryScreen
import com.io.iot.robot.base.presentation.pairing.PairingScreen
import com.io.iot.robot.base.presentation.patrol.PatrolScreen
import com.io.iot.robot.base.presentation.resources.*
import com.io.iot.robot.base.presentation.settings.SettingsScreen
import org.jetbrains.compose.resources.stringResource

private val LightColors = lightColorScheme(primary = Color(0xFF00695C))
private val DarkColors = darkColorScheme(primary = Color(0xFF80CBC4), onPrimary = Color(0xFF00332E))

@Composable
fun RobotApp(
    viewModel: AppViewModel,
    effects: DeviceEffects,
    inputs: PairingInputs,
) {
    val app by viewModel.state.collectAsState()
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors) {
        Surface(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                val stop by viewModel.emergencyStop.state.collectAsState()
                Column(Modifier.fillMaxSize()) {
                    if (app.robot != null) {
                        EmergencyStopNotice(stop)
                        if (app.confirmingDisconnect) {
                            DisconnectQuestion(viewModel::answerDisconnect)
                        }
                    }
                    Box(Modifier.weight(1f)) { CurrentScreen(app.screen, viewModel, effects, inputs) }
                }
                if (app.robot != null) {
                    // 最後に描き、どの画面でも、どの案内よりも上に置く
                    EmergencyStopButton(viewModel::stopNow, Modifier.align(Alignment.TopEnd))
                }
            }
        }
    }
    Effects(app, viewModel, effects)
}

@Composable
private fun CurrentScreen(
    screen: Screen,
    viewModel: AppViewModel,
    effects: DeviceEffects,
    inputs: PairingInputs,
) {
    when (screen) {
        Screen.CONNECT -> {
            val state by viewModel.connect.state.collectAsState()
            ConnectScreen(
                state = state,
                viewModel = viewModel.connect,
                effects = effects,
                onPair = { viewModel.openPairing() },
                onSettings = viewModel::openSettings,
                onHistory = viewModel::openHistory,
            )
        }

        Screen.PAIRING -> {
            val state by viewModel.pairing.state.collectAsState()
            PairingScreen(state, viewModel.pairing, inputs, viewModel::back)
        }

        Screen.DRIVE -> {
            val state by viewModel.drive.state.collectAsState()
            // 値はここで読まない。読むと、1枚届くたびに画面の全体を組み直す
            val video = viewModel.video.state.collectAsState()
            DriveScreen(
                state = state,
                video = video,
                onIntent = viewModel.drive::handle,
                onDisconnect = viewModel::back,
                onSettings = viewModel::openSettings,
                onTab = viewModel::openTab,
            )
        }

        Screen.PATROL -> {
            val state by viewModel.patrol.state.collectAsState()
            val route by viewModel.route.state.collectAsState()
            val drive by viewModel.drive.state.collectAsState()
            PatrolScreen(
                state = state,
                viewModel = viewModel.patrol,
                route = route,
                routes = viewModel.route,
                drive = drive,
                onDrive = viewModel.drive::handle,
                onTab = viewModel::openTab,
            )
        }

        Screen.HISTORY -> {
            val state by viewModel.history.state.collectAsState()
            val app by viewModel.state.collectAsState()
            val drive by viewModel.drive.state.collectAsState()
            val opened = app.robot != null
            HistoryScreen(
                state = state,
                viewModel = viewModel.history,
                connected = opened && drive.connection is ConnectionState.Connected,
                onTab = if (opened) viewModel::openTab else null,
                onBack = viewModel::back,
            )
        }

        Screen.ACTIONS -> {
            val state by viewModel.actions.state.collectAsState()
            val drive by viewModel.drive.state.collectAsState()
            val suffix = stringResource(Res.string.action_copy_suffix)
            ActionsScreen(
                state = state,
                viewModel = viewModel.actions,
                drive = drive,
                onDrive = viewModel.drive::handle,
                onTab = viewModel::openTab,
                onEdit = viewModel::editAction,
                onDuplicate = { viewModel.duplicateAction(it, suffix) },
            )
        }

        Screen.ACTION_EDIT -> {
            val state by viewModel.edit.state.collectAsState()
            state?.let { EditScreen(it, viewModel.edit) }
        }

        Screen.SETTINGS -> {
            val state by viewModel.settings.state.collectAsState()
            val history by viewModel.history.state.collectAsState()
            val app by viewModel.state.collectAsState()
            SettingsScreen(
                state = state,
                viewModel = viewModel.settings,
                version = viewModel.version,
                history = history,
                histories = viewModel.history,
                connected = app.robot,
                onBack = viewModel::back,
            )
        }
    }
}

@Composable
private fun Effects(
    app: AppUiState,
    viewModel: AppViewModel,
    effects: DeviceEffects,
) {
    val driving = app.screen == Screen.DRIVE
    val actions by viewModel.actions.state.collectAsState()
    val patrol by viewModel.patrol.state.collectAsState()
    // 画面が消えると、再生が途中で止まる。巡回は続くが、緊急停止をすぐ押せるように、つけたままにする
    val patrolling = app.robot != null && patrol.fresh && patrol.patrolling
    val keepScreenOn = driving || patrolling || actions.playing != null
    LaunchedEffect(driving) { effects.setLandscape(driving) }
    LaunchedEffect(keepScreenOn) { effects.setKeepScreenOn(keepScreenOn) }
    val drive by viewModel.drive.state.collectAsState()
    val safety = drive.status?.safety
    LaunchedEffect(safety) {
        if (safety == SafetyState.SAFE_STOP || safety == SafetyState.E_STOP) {
            effects.vibrate()
        }
    }
}

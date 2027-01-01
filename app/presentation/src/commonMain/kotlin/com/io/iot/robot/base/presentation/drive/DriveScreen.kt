package com.io.iot.robot.base.presentation.drive

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.domain.drive.StickInput
import com.io.iot.robot.base.domain.robot.BatteryLevel
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.RobotStatus
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.presentation.common.Notice
import com.io.iot.robot.base.presentation.common.RobotTab
import com.io.iot.robot.base.presentation.common.RobotTabs
import com.io.iot.robot.base.presentation.common.STOP_BUTTON_AREA
import com.io.iot.robot.base.presentation.common.StopAction
import com.io.iot.robot.base.presentation.common.noFloorText
import com.io.iot.robot.base.presentation.common.oneDecimal
import com.io.iot.robot.base.presentation.common.text
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.stringResource

private const val STALE_ALPHA = 0.4f
private val STICK_SIZE = 140.dp
private val NARROW_WIDTH = 500.dp

@Composable
internal fun DriveScreen(
    state: DriveUiState,
    video: State<VideoUiState>,
    onIntent: (DriveIntent) -> Unit,
    onDisconnect: () -> Unit,
    onSettings: () -> Unit,
    onTab: (RobotTab) -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(8.dp)) {
        TopBar(state, onDisconnect, onSettings, onTab)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            // 先に描き、スティックと停止の理由をどれも上に置く
            VideoImage(video, Modifier.fillMaxSize())
            Controls(state, video, onIntent)
        }
    }
}

@Composable
private fun Controls(
    state: DriveUiState,
    video: State<VideoUiState>,
    onIntent: (DriveIntent) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // iPad の画面の分割では、スティックの間に、停止の理由を読める幅が残らない
        if (maxWidth < NARROW_WIDTH) {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Center(state, video, onIntent, Modifier.weight(1f).fillMaxWidth())
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    DriveStick(state, onIntent)
                    HeadStick(state, onIntent)
                }
            }
        } else {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DriveStick(state, onIntent, Modifier.fillMaxHeight())
                Center(state, video, onIntent, Modifier.weight(1f).fillMaxHeight())
                HeadStick(state, onIntent, Modifier.fillMaxHeight())
            }
        }
    }
}

@Composable
private fun DriveStick(
    state: DriveUiState,
    onIntent: (DriveIntent) -> Unit,
    modifier: Modifier = Modifier,
) = StickColumn(
    label = stringResource(Res.string.drive_stick_label),
    description = stringResource(Res.string.drive_stick),
    active = state.phase == DrivePhase.DRIVING,
    onMove = { input, touching -> onIntent(DriveIntent.MoveDrive(input, touching)) },
    modifier = modifier,
)

@Composable
private fun HeadStick(
    state: DriveUiState,
    onIntent: (DriveIntent) -> Unit,
    modifier: Modifier = Modifier,
) = StickColumn(
    label = stringResource(Res.string.head_stick_label),
    description = stringResource(Res.string.head_stick),
    active = state.phase == DrivePhase.DRIVING,
    onMove = { input, touching -> onIntent(DriveIntent.MoveHead(input, touching)) },
    modifier = modifier,
)

@Composable
private fun TopBar(
    state: DriveUiState,
    onDisconnect: () -> Unit,
    onSettings: () -> Unit,
    onTab: (RobotTab) -> Unit,
) {
    FlowRow(
        // 右上は、緊急停止ボタンのために空ける
        Modifier.fillMaxWidth().padding(end = STOP_BUTTON_AREA),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        RobotTabs(RobotTab.DRIVE, onTab)
        TextButton(onClick = onDisconnect) { Text(stringResource(Res.string.drive_disconnect)) }
        TextButton(onClick = onSettings) { Text(stringResource(Res.string.settings)) }
        val stale = Modifier.alpha(if (state.fresh) 1f else STALE_ALPHA)
        val status = state.status
        val unknown = stringResource(Res.string.unknown_value)
        Text(status?.let { stringResource(it.mode.text) } ?: unknown, stale)
        Text(batteryText(status, unknown), stale)
        val delayMs = (state.connection as? ConnectionState.Connected)?.roundTripMs
        Text(stringResource(Res.string.drive_delay, delayMs?.toString() ?: unknown), stale)
        if (state.otherControls) {
            Text(stringResource(Res.string.drive_other_controller))
        }
    }
}

@Composable
private fun batteryText(
    status: RobotStatus?,
    unknown: String,
): String {
    val volts = status?.batteryVolts?.let(::oneDecimal) ?: unknown
    val resource =
        when (status?.batteryLevel) {
            BatteryLevel.LOW -> Res.string.drive_battery_low
            BatteryLevel.CRITICAL -> Res.string.drive_battery_critical
            BatteryLevel.NORMAL, BatteryLevel.UNKNOWN, null -> Res.string.drive_battery
        }
    return stringResource(resource, volts)
}

@Composable
private fun StickColumn(
    label: String,
    description: String,
    active: Boolean,
    onMove: (StickInput, Boolean) -> Unit,
    modifier: Modifier,
) {
    Column(
        modifier.width(STICK_SIZE),
        verticalArrangement = Arrangement.Bottom,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        OverVideo {
            Text(label, Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.labelMedium)
        }
        Stick(description, active, onMove, Modifier.size(STICK_SIZE))
    }
}

@Composable
private fun Center(
    state: DriveUiState,
    video: State<VideoUiState>,
    onIntent: (DriveIntent) -> Unit,
    modifier: Modifier,
) {
    Column(
        modifier.verticalScroll(rememberScrollState()),
        // 収まるときは下に寄せ、映像の真ん中を空ける
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ConnectionMessage(state.connection)
        state.notice?.let { Notice(it) { onIntent(DriveIntent.DismissNotice) } }
        if (state.status != null) {
            Box(Modifier.alpha(if (state.fresh) 1f else STALE_ALPHA)) { SafetyPanel(state, onIntent) }
        }
        VideoMessage(video)
        DriveButton(state, onIntent)
    }
}

@Composable
internal fun ConnectionMessage(connection: ConnectionState) {
    val text =
        when (connection) {
            is ConnectionState.Connected -> {
                if (!connection.poweringOff) return
                poweringOffText()
            }

            ConnectionState.Disconnected -> {
                return
            }

            ConnectionState.Connecting -> {
                stringResource(Res.string.connection_connecting)
            }

            is ConnectionState.Reconnecting -> {
                if (connection.poweredOff) {
                    poweringOffText()
                } else {
                    stringResource(Res.string.connection_reconnecting, connection.attempt.toString())
                }
            }

            is ConnectionState.Failed -> {
                stringResource(connection.cause.text)
            }
        }
    Card(Modifier.fillMaxWidth()) {
        Text(text, Modifier.padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@Composable
private fun poweringOffText() =
    stringResource(Res.string.connection_power_off) + "\n" + stringResource(Res.string.connection_power_switch)

@Composable
private fun DriveButton(
    state: DriveUiState,
    onIntent: (DriveIntent) -> Unit,
) {
    when (state.phase) {
        DrivePhase.DRIVING -> {
            FilledTonalButton(onClick = { onIntent(DriveIntent.End) }) { Text(stringResource(Res.string.drive_end)) }
        }

        DrivePhase.STARTING -> {
            OverVideo { Text(stringResource(Res.string.drive_starting), Modifier.padding(8.dp)) }
        }

        DrivePhase.IDLE -> {
            Button(
                onClick = { onIntent(DriveIntent.Start) },
                enabled = state.canStart,
                modifier = Modifier.heightIn(min = 56.dp),
                // 押せない間も、明るい映像の上で読めるようにする
                colors =
                    ButtonDefaults.buttonColors(
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
            ) { Text(stringResource(Res.string.drive_start)) }
            if (state.readyToStart && !state.sticksReleased) {
                OverVideo {
                    Text(
                        stringResource(Res.string.drive_release_sticks),
                        Modifier.padding(8.dp),
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
internal fun SafetyPanel(
    state: DriveUiState,
    onIntent: (DriveIntent) -> Unit,
) {
    val status = state.status ?: return
    when {
        status.safety == SafetyState.UNKNOWN -> {
            StopCard {
                Reason(stringResource(Res.string.safety_unknown), stringResource(Res.string.safety_unknown_guide))
            }
        }

        status.safety != SafetyState.OK -> {
            StopCard { Reasons(state, onIntent) }
        }

        state.noFloor -> {
            StopCard {
                Reason(
                    stringResource(Res.string.reason_no_floor_title),
                    stringResource(Res.string.reason_no_floor_guide),
                )
            }
        }
    }
}

@Composable
private fun StopCard(content: @Composable () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@Composable
private fun Reasons(
    state: DriveUiState,
    onIntent: (DriveIntent) -> Unit,
) {
    val safety = stringResource(state.status!!.safety.text)
    val byAction = state.reasons.groupBy { it.text.action }
    val shown = state.shownReasons()
    val enabled = state.fresh && !state.answering
    val stopped = byAction[StopAction.RELEASE].orEmpty()
    val others = state.reasons - stopped.toSet()

    @Composable
    fun list(reasons: List<StopReason>) =
        reasons.forEach { reason ->
            val text = if (reason == StopReason.CLIFF && state.liftedWhileStopped) noFloorText else reason.text
            val title = stringResource(text.title)
            Reason(
                title,
                stringResource(text.guide),
                stringResource(Res.string.safety_announcement, safety, title),
            )
        }

    list(stopped)
    if (stopped.isNotEmpty()) {
        AnswerButton(stringResource(Res.string.reason_release), enabled) { onIntent(DriveIntent.Release) }
    }
    list(others)
    if (StopAction.ACKNOWLEDGE in byAction) {
        AnswerButton(stringResource(Res.string.reason_acknowledge), enabled) {
            onIntent(DriveIntent.Acknowledge(shown))
        }
    }
}

@Composable
private fun AnswerButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        colors =
            ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            ),
        modifier = Modifier.heightIn(min = 48.dp),
    ) { Text(text) }
}

@Composable
private fun Reason(
    title: String,
    guide: String,
    announcement: String = title,
) {
    Column {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            modifier =
                Modifier.semantics {
                    heading()
                    liveRegion = LiveRegionMode.Assertive
                    contentDescription = announcement
                },
        )
        Text(guide, style = MaterialTheme.typography.bodyMedium)
    }
}

package com.io.iot.robot.base.presentation.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.domain.pairing.PairedRobotStore
import com.io.iot.robot.base.domain.pairing.UnpairRobotUseCase
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotConstants.Drive
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotError
import com.io.iot.robot.base.domain.settings.DriveSettingsStore
import com.io.iot.robot.base.domain.settings.SpeedLimit
import com.io.iot.robot.base.presentation.common.ErrorText
import com.io.iot.robot.base.presentation.common.ScreenColumn
import com.io.iot.robot.base.presentation.common.SectionTitle
import com.io.iot.robot.base.presentation.common.oneDecimal
import com.io.iot.robot.base.presentation.resources.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

data class SettingsUiState(
    val maxLinearMps: Double = SpeedLimit.DEFAULT_MPS,
    val robots: List<PairedRobot> = emptyList(),
    val removing: Boolean = false,
    /** 本体に届かず、解除できなかった機体。 */
    val notReached: String? = null,
    val error: RobotError? = null,
)

class SettingsViewModel(
    private val settings: DriveSettingsStore,
    robots: PairedRobotStore,
    private val unpair: UnpairRobotUseCase,
    private val scope: CoroutineScope,
    /** 操縦中の機体を消す前に、操縦と接続を終える。切断しなかったら false。 */
    private val beforeRemoving: suspend (PairedRobot) -> Boolean,
) {
    private val local = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> =
        combine(local, settings.maxLinearMps, robots.robots) { state, maxLinearMps, saved ->
            state.copy(maxLinearMps = maxLinearMps, robots = saved)
        }.stateIn(scope, SharingStarted.Eagerly, SettingsUiState())

    fun setMaxLinearMps(value: Double) {
        // 0.1 刻みにそろえる
        scope.launch {
            val saved = settings.saveMaxLinearMps((value * 10).roundToInt() / 10.0)
            local.update { it.copy(error = saved.robotError) }
        }
    }

    fun remove(robot: PairedRobot) =
        removing {
            if (!beforeRemoving(robot)) {
                return@removing
            }
            val result = unpair(robot)
            local.update {
                it.copy(error = result.robotError, notReached = robot.robotId.takeIf { result.isFailure })
            }
        }

    fun forget(robot: PairedRobot) =
        removing {
            val result = unpair.forget(robot)
            local.update { it.copy(error = result.robotError, notReached = null) }
        }

    private fun removing(block: suspend () -> Unit) {
        if (local.value.removing) {
            return
        }
        local.update { it.copy(removing = true) }
        scope.launch {
            try {
                block()
            } finally {
                local.update { it.copy(removing = false) }
            }
        }
    }
}

@Composable
internal fun SettingsScreen(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    version: String,
    onBack: () -> Unit,
) {
    ScreenColumn(stringResource(Res.string.settings_title)) {
        val speed = stringResource(Res.string.settings_speed, oneDecimal(state.maxLinearMps))
        SectionTitle(speed)
        Slider(
            value = state.maxLinearMps.toFloat(),
            onValueChange = { viewModel.setMaxLinearMps(it.toDouble()) },
            valueRange = SpeedLimit.MIN_MPS.toFloat()..Drive.FORWARD_MAX_MPS.toFloat(),
            steps = 3,
            modifier = Modifier.semantics { contentDescription = speed },
        )
        Text(stringResource(Res.string.settings_speed_guide))
        SectionTitle(stringResource(Res.string.settings_robots))
        if (state.robots.isEmpty()) {
            Text(stringResource(Res.string.settings_no_robots))
        }
        ErrorText(state.error)
        state.robots.forEach { robot ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
                    Text(robot.name)
                    OutlinedButton(onClick = { viewModel.remove(robot) }, enabled = !state.removing) {
                        Text(stringResource(Res.string.settings_unpair))
                    }
                    if (state.notReached == robot.robotId) {
                        TextButton(onClick = { viewModel.forget(robot) }, enabled = !state.removing) {
                            Text(stringResource(Res.string.settings_forget))
                        }
                    }
                }
            }
        }
        Text(stringResource(Res.string.settings_version, version))
        TextButton(onClick = onBack) { Text(stringResource(Res.string.back)) }
    }
}

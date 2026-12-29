package com.io.iot.robot.base.presentation.pairing

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.io.iot.robot.base.domain.pairing.PairRobotUseCase
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotError
import com.io.iot.robot.base.presentation.common.ErrorText
import com.io.iot.robot.base.presentation.common.PairingInputs
import com.io.iot.robot.base.presentation.common.ScreenColumn
import com.io.iot.robot.base.presentation.resources.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

data class PairingUiState(
    /** 登録していない機体を選んで来た。 */
    val unpaired: Boolean = false,
    val sending: Boolean = false,
    val error: RobotError? = null,
)

class PairingViewModel(
    private val pair: PairRobotUseCase,
    private val scope: CoroutineScope,
    private val onPaired: (PairedRobot) -> Unit,
) {
    private val _state = MutableStateFlow(PairingUiState())
    val state: StateFlow<PairingUiState> = _state.asStateFlow()

    fun reset(unpaired: Boolean) {
        _state.value = PairingUiState(unpaired = unpaired)
    }

    /** 失敗した後は、人がやり直すまで送らない。読み取り続けると、5回の失敗で受付が閉じる。 */
    fun onText(text: String) {
        if (_state.value.sending || _state.value.error != null) {
            return
        }
        _state.value = _state.value.copy(sending = true)
        scope.launch {
            val result = pair(text)
            _state.value = _state.value.copy(sending = false, error = result.robotError)
            result.onSuccess(onPaired)
        }
    }

    fun retry() {
        _state.value = _state.value.copy(error = null)
    }
}

@Composable
internal fun PairingScreen(
    state: PairingUiState,
    viewModel: PairingViewModel,
    inputs: PairingInputs,
    onBack: () -> Unit,
) {
    ScreenColumn(stringResource(Res.string.pairing_title)) {
        when {
            state.sending -> {
                Text(stringResource(Res.string.pairing_sending))
            }

            state.error != null -> {
                ErrorText(state.error)
                Button(onClick = viewModel::retry) { Text(stringResource(Res.string.pairing_again)) }
            }

            else -> {
                Text(stringResource(if (state.unpaired) Res.string.connect_unpaired else Res.string.pairing_guide))
                inputs.scanner?.invoke(viewModel::onText) ?: Text(stringResource(Res.string.not_supported))
                inputs.paste?.invoke(viewModel::onText)
            }
        }
        TextButton(onClick = onBack) { Text(stringResource(Res.string.back)) }
    }
}

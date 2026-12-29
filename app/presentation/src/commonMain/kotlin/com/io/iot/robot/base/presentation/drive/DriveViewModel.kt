package com.io.iot.robot.base.presentation.drive

import com.io.iot.robot.base.domain.drive.DriveSessionUseCase
import com.io.iot.robot.base.domain.drive.HeadSessionUseCase
import com.io.iot.robot.base.domain.drive.StickInput
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.ControlledRequestUseCase
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.RequestIds
import com.io.iot.robot.base.domain.robot.RobotGateway
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.domain.robot.robotError
import com.io.iot.robot.base.domain.settings.DriveSettingsStore
import com.io.iot.robot.base.domain.settings.SpeedLimit
import com.io.iot.robot.base.presentation.common.StopAction
import com.io.iot.robot.base.presentation.common.text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class DriveViewModel(
    private val gateway: RobotGateway,
    private val requests: ControlledRequestUseCase,
    private val settings: DriveSettingsStore,
    private val ids: RequestIds,
    private val scope: CoroutineScope,
) {
    private val local = MutableStateFlow(DriveUiState())
    val state: StateFlow<DriveUiState> =
        combine(local, gateway.connection, gateway.status) { state, connection, status ->
            state.copy(connection = connection, status = status)
        }.stateIn(scope, SharingStarted.Eagerly, DriveUiState())

    private val driveSession = DriveSessionUseCase(gateway)
    private val headSession = HeadSessionUseCase(gateway)
    private val driveStick = MutableStateFlow(StickInput.CENTER)
    private val headStick = MutableStateFlow(StickInput.CENTER)
    private var touchingDrive = false
    private var touchingHead = false
    private var driving: Job? = null

    fun handle(intent: DriveIntent) {
        when (intent) {
            DriveIntent.Start -> {
                start()
            }

            DriveIntent.End -> {
                scope.launch { end() }
            }

            is DriveIntent.MoveDrive -> {
                touchingDrive = intent.touching
                driveStick.value = if (intent.touching) intent.input else StickInput.CENTER
                updateSticks()
            }

            is DriveIntent.MoveHead -> {
                touchingHead = intent.touching
                headStick.value = if (intent.touching) intent.input else StickInput.CENTER
                updateSticks()
            }

            is DriveIntent.Acknowledge -> {
                // 確認では消せない理由と、知らない理由は送らない
                val reasons = intent.shown.filterTo(mutableSetOf()) { it.text.action == StopAction.ACKNOWLEDGE }
                if (reasons.isNotEmpty()) answer { requests.acknowledge(reasons) }
            }

            DriveIntent.Release -> {
                answer { requests.release() }
            }

            DriveIntent.DismissNotice -> {
                local.update { it.copy(notice = null) }
            }
        }
    }

    /** 速度 0 を送って、操縦をやめる。本体への終了の要求は end() で送る。 */
    fun halt() {
        driving?.cancel()
    }

    /** 操縦を終え、操縦権を返す。画面を離れるとき、背面に回るときも呼ぶ。 */
    suspend fun end() {
        val job = driving ?: return
        driving = null
        // 取り消すと、最後に速度 0 が送られる
        job.cancelAndJoin()
        gateway.request(RobotRequest.StopMode(ids.next()))
        if (gateway.status.value?.controller == Controller.SELF) {
            gateway.request(RobotRequest.ReleaseControl(ids.next()))
        }
    }

    private fun updateSticks() = local.update { it.copy(sticksReleased = !touchingDrive && !touchingHead) }

    private fun answer(send: suspend () -> Result<Unit>) {
        if (local.value.answering) {
            return
        }
        local.update { it.copy(answering = true, notice = null) }
        scope.launch {
            val result = send()
            local.update { it.copy(answering = false, notice = result.robotError) }
        }
    }

    private fun start() {
        // 表示の更新を待たず、今の値で判断する
        val now = local.value.copy(connection = gateway.connection.value, status = gateway.status.value)
        if (!now.canStart) {
            return
        }
        local.update { it.copy(phase = DrivePhase.STARTING, notice = null) }
        driving =
            scope.launch {
                try {
                    val started = requests.startManual()
                    if (started.isSuccess) {
                        local.update { it.copy(phase = DrivePhase.DRIVING) }
                        driveUntilStopped()
                    } else {
                        local.update { it.copy(notice = started.robotError) }
                    }
                } finally {
                    local.update { it.copy(phase = DrivePhase.IDLE) }
                }
            }
    }

    /** 接続か MANUAL が終わったら戻る。つながり直しても、続きから動かさない。 */
    private suspend fun driveUntilStopped() =
        coroutineScope {
            val robotMaxMps = gateway.status.value?.maxLinearMps ?: 0.0
            val maxMps = SpeedLimit.effectiveMps(settings.maxLinearMps.first(), robotMaxMps)
            val sessions =
                launch {
                    launch { headSession(headStick) }
                    driveSession(driveStick, maxMps)
                }
            withTimeoutOrNull(MANUAL_WAIT_MS) { awaitMode { it == Mode.MANUAL } }
            awaitMode { it != Mode.MANUAL }
            sessions.cancelAndJoin()
        }

    private suspend fun awaitMode(accept: (Mode?) -> Boolean) {
        combine(gateway.connection, gateway.status) { connection, status ->
            connection !is ConnectionState.Connected || accept(status?.mode)
        }.first { it }
    }

    private companion object {
        /** 開始の応答より遅れて、MANUAL の status が届くまで待つ時間。 */
        const val MANUAL_WAIT_MS = 1000L
    }
}

/** 押した時の画面に出ていた理由。 */
internal fun DriveUiState.shownReasons(): Set<StopReason> = reasons.toSet()

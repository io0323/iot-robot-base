package com.io.iot.robot.base.domain.safety

import com.io.iot.robot.base.domain.robot.RequestIds
import com.io.iot.robot.base.domain.robot.RobotGateway
import com.io.iot.robot.base.domain.robot.RobotRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class EmergencyStopState {
    READY,
    SENDING,

    /** 1秒たっても応答がない。送信は続けている。 */
    NOT_DELIVERED,
}

/** 応答があるまで緊急停止を送り続ける。scope はアプリ全体のものを渡し、画面を移っても止めない。 */
class EmergencyStopUseCase(
    private val gateway: RobotGateway,
    private val ids: RequestIds,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(EmergencyStopState.READY)
    val state: StateFlow<EmergencyStopState> = _state.asStateFlow()
    private var job: Job? = null

    operator fun invoke() {
        if (job?.isActive == true) {
            return
        }
        _state.value = EmergencyStopState.SENDING
        job = scope.launch { sendUntilDelivered(RobotRequest.EmergencyStop(ids.next())) }
    }

    /** 利用者が自分で切断したときだけ呼ぶ。 */
    fun cancel() {
        job?.cancel()
        _state.value = EmergencyStopState.READY
    }

    private suspend fun sendUntilDelivered(request: RobotRequest.EmergencyStop) =
        coroutineScope {
            val warning =
                launch {
                    delay(WARN_AFTER_MS)
                    _state.value = EmergencyStopState.NOT_DELIVERED
                }
            while (!deliver(request)) {
                // 同じ request_id で送り直す
            }
            warning.cancel()
            _state.value = EmergencyStopState.READY
        }

    /** 応答が早く届いても、失敗なら次を送るまで RESEND_MS 空ける。 */
    private suspend fun deliver(request: RobotRequest.EmergencyStop): Boolean =
        coroutineScope {
            val interval = async { delay(RESEND_MS) }
            val delivered = withTimeoutOrNull(RESEND_MS) { gateway.request(request).isSuccess } ?: false
            if (!delivered) {
                interval.await()
            }
            interval.cancel()
            delivered
        }

    private companion object {
        const val RESEND_MS = 200L
        const val WARN_AFTER_MS = 1000L
    }
}

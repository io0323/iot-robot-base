package com.io.iot.robot.base.domain.robot

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 操縦権の必要な要求を送る。なければ先に取り、取れなければ本来の要求は送らない。
 *
 * 操縦権を勝手に取らないため、人がボタンを押したときにだけ呼ぶ。
 */
class ControlledRequestUseCase(
    private val gateway: RobotGateway,
    private val ids: RequestIds,
) {
    /** 取ったか、取る要求の途中。status は遅れて届くので、それだけでは返し忘れる。 */
    private var mayHold = false

    /** 返した後に、返す前の status が残っている。取り直す必要がある。 */
    private var released = false

    /** 返している途中で次の操作を始めると、新しく取った操縦権まで返してしまう。順番に行う。 */
    private val order = Mutex()

    suspend fun startManual(): Result<Unit> = send { RobotRequest.StartMode(it, Mode.MANUAL) }

    suspend fun startAction(actionId: String): Result<Unit> = send { RobotRequest.StartMode(it, Mode.ACTION, actionId) }

    /** routeRevision は、画面に出ているルートの版。本体と違えば REVISION_CONFLICT になり、走らない。 */
    suspend fun startPatrol(routeRevision: Int): Result<Unit> =
        send { RobotRequest.StartMode(it, Mode.PATROL, routeRevision = routeRevision) }

    /**
     * 巡回の「中止」。始めた後に画面を離れると操縦権を返しているので、取り直してから送る。
     *
     * ほかの端末が持っていれば CONTROL_BUSY になり、mode.stop は送らない。
     */
    suspend fun stopPatrol(): Result<Unit> = send { RobotRequest.StopMode(it) }

    /** reasons は、押した時に画面へ出していた理由だけにする。後から増えた理由を確認済みにしない。 */
    suspend fun acknowledge(reasons: Set<StopReason>): Result<Unit> = send { RobotRequest.AcknowledgeStop(it, reasons) }

    suspend fun release(): Result<Unit> = send { RobotRequest.ReleaseEmergencyStop(it) }

    /** 操縦と再生の「止める」。操縦権は返さない。 */
    suspend fun stopMode(): Result<Unit> = gateway.request(RobotRequest.StopMode(ids.next()))

    /**
     * 操作を終え、操縦権を返す。画面を離れるとき、背面に回るときに呼ぶ。
     *
     * 確認や解除だけを行った後も、持ったままにすると、ほかの端末が操縦できない。
     */
    suspend fun finish(stopMode: Boolean) =
        order.withLock {
            if (stopMode) {
                stopMode()
            }
            val shownAsHeld = !released && gateway.status.value?.controller == Controller.SELF
            if (mayHold || shownAsHeld) {
                mayHold = false
                released = true
                gateway.request(RobotRequest.ReleaseControl(ids.next()))
            }
        }

    private suspend fun send(request: (String) -> RobotRequest): Result<Unit> =
        order.withLock { acquireAndSend(request) }

    private suspend fun acquireAndSend(request: (String) -> RobotRequest): Result<Unit> {
        if (released || gateway.status.value?.controller != Controller.SELF) {
            // 途中で取り消されても、本体には届いているかもしれない
            mayHold = true
            val acquired = gateway.request(RobotRequest.AcquireControl(ids.next()))
            if (acquired.isFailure) {
                // 応答がないだけなら、取れているかもしれない
                mayHold = acquired.robotError == RobotError.NO_RESPONSE
                return acquired
            }
            released = false
        }
        mayHold = true
        return gateway.request(request(ids.next()))
    }
}

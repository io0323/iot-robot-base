package com.io.iot.robot.base.domain.robot

/**
 * 操縦権の必要な要求を送る。なければ先に取り、取れなければ本来の要求は送らない。
 *
 * 操縦権を勝手に取らないため、人がボタンを押したときにだけ呼ぶ。
 */
class ControlledRequestUseCase(
    private val gateway: RobotGateway,
    private val ids: RequestIds,
) {
    suspend fun startManual(): Result<Unit> = send { RobotRequest.StartMode(it, Mode.MANUAL) }

    /** reasons は、押した時に画面へ出していた理由だけにする。後から増えた理由を確認済みにしない。 */
    suspend fun acknowledge(reasons: Set<StopReason>): Result<Unit> = send { RobotRequest.AcknowledgeStop(it, reasons) }

    suspend fun release(): Result<Unit> = send { RobotRequest.ReleaseEmergencyStop(it) }

    private suspend fun send(request: (String) -> RobotRequest): Result<Unit> {
        if (gateway.status.value?.controller != Controller.SELF) {
            val acquired = gateway.request(RobotRequest.AcquireControl(ids.next()))
            if (acquired.isFailure) {
                return acquired
            }
        }
        return gateway.request(request(ids.next()))
    }
}

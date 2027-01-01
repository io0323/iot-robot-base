package com.io.iot.robot.base.domain.drive

import com.io.iot.robot.base.domain.robot.RobotConstants.Drive
import com.io.iot.robot.base.domain.robot.RobotConstants.Head
import com.io.iot.robot.base.domain.robot.RobotGateway
import com.io.iot.robot.base.domain.robot.RobotStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/**
 * 右のスティックで首を動かす。倒している間だけ動き、離すとその角度で止まる。
 *
 * 本体は、最初の指令で首を中央に合わせ、落ち着くまで角度を「不明」とする。その間は中央だけを送る。
 */
class HeadSessionUseCase(
    private val gateway: RobotGateway,
) {
    suspend operator fun invoke(stick: StateFlow<StickInput>) {
        while (true) {
            stick.first { it.isTilted }
            var angle: HeadCommand? = null
            while (stick.value.isTilted) {
                angle = (angle ?: gateway.status.value?.headAngle)?.moved(stick.value)
                gateway.head(angle ?: CENTER)
                delay(Drive.PERIOD_MS.toLong())
            }
        }
    }

    private val RobotStatus.headAngle: HeadCommand?
        get() = headPanDeg?.let { pan -> headTiltDeg?.let { tilt -> HeadCommand(pan, tilt) } }

    private val StickInput.isTilted get() = StickInput.shape(x) != 0.0 || StickInput.shape(y) != 0.0

    private fun HeadCommand.moved(stick: StickInput) =
        HeadCommand(
            // 首は左が正なので、右へ倒すと減らす
            panDeg = (panDeg - StickInput.shape(stick.x) * STEP_DEG).coerceIn(Head.PAN_MIN_DEG, Head.PAN_MAX_DEG),
            tiltDeg = (tiltDeg + StickInput.shape(stick.y) * STEP_DEG).coerceIn(Head.TILT_MIN_DEG, Head.TILT_MAX_DEG),
        )

    private companion object {
        val CENTER = HeadCommand(panDeg = 0.0, tiltDeg = 0.0)
        const val MAX_DPS = 60.0
        const val STEP_DEG = MAX_DPS * Drive.PERIOD_MS / 1000
    }
}

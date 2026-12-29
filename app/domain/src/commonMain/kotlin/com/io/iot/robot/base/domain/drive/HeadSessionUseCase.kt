package com.io.iot.robot.base.domain.drive

import com.io.iot.robot.base.domain.robot.RobotConstants.Drive
import com.io.iot.robot.base.domain.robot.RobotConstants.Head
import com.io.iot.robot.base.domain.robot.RobotGateway
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/**
 * 右のスティックで首を動かす。倒している間だけ動き、離すとその角度で止まる。
 *
 * 首の角度が分からない間は送らない。0 度とみなすと、最初の指令で急に動く。
 */
class HeadSessionUseCase(
    private val gateway: RobotGateway,
) {
    suspend operator fun invoke(stick: StateFlow<StickInput>) {
        while (true) {
            stick.first { it.isTilted }
            var angle =
                gateway.status
                    .first { it?.headPanDeg != null && it.headTiltDeg != null }!!
                    .let { HeadCommand(panDeg = it.headPanDeg!!, tiltDeg = it.headTiltDeg!!) }
            while (stick.value.isTilted) {
                angle = angle.moved(stick.value)
                gateway.head(angle)
                delay(Drive.PERIOD_MS.toLong())
            }
        }
    }

    private val StickInput.isTilted get() = StickInput.shape(x) != 0.0 || StickInput.shape(y) != 0.0

    private fun HeadCommand.moved(stick: StickInput) =
        HeadCommand(
            // 首は左が正なので、右へ倒すと減らす
            panDeg = (panDeg - StickInput.shape(stick.x) * STEP_DEG).coerceIn(Head.PAN_MIN_DEG, Head.PAN_MAX_DEG),
            tiltDeg = (tiltDeg + StickInput.shape(stick.y) * STEP_DEG).coerceIn(Head.TILT_MIN_DEG, Head.TILT_MAX_DEG),
        )

    private companion object {
        const val MAX_DPS = 60.0
        const val STEP_DEG = MAX_DPS * Drive.PERIOD_MS / 1000
    }
}

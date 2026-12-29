package com.io.iot.robot.base.domain.drive

import com.io.iot.robot.base.domain.robot.RobotConstants.Drive
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sign

/** スティックの傾き。x は右、y は上が正で、どちらも -1〜1。 */
data class StickInput(
    val x: Double,
    val y: Double,
) {
    /**
     * 上へ倒すと前進、左へ倒すと左（反時計回り）に旋回する。
     *
     * 本体は上限を超えた指令を捨てるので、超える値を作らない。
     */
    fun toCommand(maxLinearMps: Double): DriveCommand {
        val forwardMps = if (maxLinearMps.isFinite()) maxLinearMps.coerceIn(0.0, Drive.FORWARD_MAX_MPS) else 0.0
        val vertical = shape(y)
        val limitMps = if (vertical < 0) min(forwardMps, Drive.BACKWARD_MAX_MPS) else forwardMps
        return DriveCommand(
            linearMps = vertical * limitMps + 0.0,
            angularRps = -shape(x) * Drive.ANGULAR_DEFAULT_RPS + 0.0,
        )
    }

    companion object {
        val CENTER = StickInput(x = 0.0, y = 0.0)
        private const val DEAD_ZONE = 0.1

        /** 中央の遊びを除き、低速を細かく操作できる曲線にする。 */
        internal fun shape(value: Double): Double {
            if (value.isNaN()) {
                return 0.0
            }
            val s = ((abs(value) - DEAD_ZONE) / (1 - DEAD_ZONE)).coerceIn(0.0, 1.0)
            return sign(value) * (0.5 * s + 0.5 * s * s * s)
        }
    }
}

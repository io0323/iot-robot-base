package com.io.iot.robot.base.domain.drive

import com.io.iot.robot.base.domain.robot.RobotConstants.Drive
import com.io.iot.robot.base.domain.robot.RobotGateway
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** 取り消されるまで走行の指令を送り続け、最後に必ず速度 0 を送る。 */
class DriveSessionUseCase(
    private val gateway: RobotGateway,
) {
    suspend operator fun invoke(
        stick: StateFlow<StickInput>,
        maxLinearMps: Double,
    ) {
        try {
            while (true) {
                val sent = stick.value
                gateway.drive(sent.toCommand(maxLinearMps))
                delay(Drive.MIN_INTERVAL_MS.toLong())
                withTimeoutOrNull((Drive.PERIOD_MS - Drive.MIN_INTERVAL_MS).toLong()) {
                    stick.first { it != sent }
                }
            }
        } finally {
            gateway.drive(DriveCommand.ZERO)
        }
    }
}

package com.io.iot.robot.base.domain.drive

import com.io.iot.robot.base.domain.robot.RobotConstants.Drive
import kotlin.test.Test
import kotlin.test.assertEquals

class StickInputTest {
    private fun linear(
        y: Double,
        max: Double = 0.3,
    ) = StickInput(0.0, y).toCommand(max).linearMps

    private fun angular(x: Double) = StickInput(x, 0.0).toCommand(0.3).angularRps

    @Test
    fun followsTheCurve() {
        assertEquals(0.0, linear(0.1))
        assertEquals(0.0, linear(-0.1))
        assertEquals(0.266 * 0.3, linear(0.5), 0.0003)
        assertEquals(0.3, linear(1.0), 1e-9)
    }

    @Test
    fun leftTurnsCounterclockwise() {
        assertEquals(Drive.ANGULAR_DEFAULT_RPS, angular(-1.0), 1e-9)
        assertEquals(-Drive.ANGULAR_DEFAULT_RPS, angular(1.0), 1e-9)
    }

    @Test
    fun neverExceedsTheLimits() {
        assertEquals(-Drive.BACKWARD_MAX_MPS, linear(-1.0), 1e-9)
        assertEquals(-0.1, linear(-1.0, max = 0.1), 1e-9)
        assertEquals(Drive.FORWARD_MAX_MPS, linear(5.0, max = 9.0), 1e-9)
        assertEquals(0.0, linear(1.0, max = Double.NaN))
        assertEquals(0.0, linear(1.0, max = -1.0))
        assertEquals(DriveCommand.ZERO, StickInput(Double.NaN, Double.NaN).toCommand(0.3))
    }
}

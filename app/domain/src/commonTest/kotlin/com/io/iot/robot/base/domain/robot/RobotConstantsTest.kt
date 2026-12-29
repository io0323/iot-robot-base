package com.io.iot.robot.base.domain.robot

import com.io.iot.robot.base.domain.drive.DriveCommand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RobotConstantsTest {
    @Test
    fun limitsKeepTheirUnits() {
        val tiltStopDeg: Double = RobotConstants.Safety.TILT_STOP_DEG
        val ttlMaxMs: Int = RobotConstants.Drive.TTL_MAX_MS
        assertEquals(30.0, tiltStopDeg)
        assertTrue(RobotConstants.Drive.PERIOD_MS < ttlMaxMs)
    }

    @Test
    fun zeroCommandStops() {
        assertEquals(DriveCommand(linearMps = 0.0, angularRps = 0.0), DriveCommand.ZERO)
    }
}

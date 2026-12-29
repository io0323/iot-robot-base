package com.io.iot.robot.base.domain.drive

data class DriveCommand(
    val linearMps: Double,
    val angularRps: Double,
) {
    companion object {
        val ZERO = DriveCommand(linearMps = 0.0, angularRps = 0.0)
    }
}

data class HeadCommand(
    val panDeg: Double,
    val tiltDeg: Double,
)

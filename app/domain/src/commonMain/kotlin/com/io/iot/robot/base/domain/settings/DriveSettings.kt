package com.io.iot.robot.base.domain.settings

import com.io.iot.robot.base.domain.robot.RobotConstants.Drive
import kotlinx.coroutines.flow.Flow

/** 操縦の速度の上限。本体の上限より低くすることだけができる。 */
object SpeedLimit {
    const val MIN_MPS = 0.1
    const val DEFAULT_MPS = Drive.FORWARD_DEFAULT_MPS

    fun effectiveMps(
        settingMps: Double,
        robotMaxMps: Double,
    ): Double = minOf(settingMps, robotMaxMps)
}

interface DriveSettingsStore {
    val maxLinearMps: Flow<Double>

    /** 書けなければ STORAGE_FAILED。 */
    suspend fun saveMaxLinearMps(value: Double): Result<Unit>
}

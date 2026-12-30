package com.io.iot.robot.base.data.local

import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.CancellationException

/** 端末への読み書き。原因の例外は渡さない。文に中身が入りうる。 */
internal suspend fun <T> storing(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        robotFailure(RobotError.STORAGE_FAILED)
    }

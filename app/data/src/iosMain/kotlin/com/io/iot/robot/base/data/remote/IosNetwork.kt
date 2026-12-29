package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotException
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin

actual fun createRobotHttpClient(): HttpClient = HttpClient(Darwin) { configureForRobot() }

/** 名前の解決は P5 で作る。IP アドレスでの接続には影響しない。 */
class UnsupportedHostResolver : HostResolver {
    override suspend fun resolve(host: String): List<String> = throw RobotException(RobotError.NOT_SUPPORTED)
}

package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.pairing.PairingApi
import com.io.iot.robot.base.domain.pairing.RobotInfo
import io.ktor.http.HttpMethod

class PairingHttpApi(
    private val http: RobotHttp,
) : PairingApi {
    override suspend fun info(
        host: String,
        port: Int,
    ): Result<RobotInfo> =
        http.call(host, port, HttpMethod.Get, "/v1/info") {
            val info = protocolJson.decodeFromString<InfoDto>(it)
            RobotInfo(info.robotId, info.name, info.version, info.protocol, info.pairingOpen)
        }

    override suspend fun pair(
        host: String,
        port: Int,
        secret: String,
        deviceName: String,
    ): Result<AccessToken> {
        val body = protocolJson.encodeToString(PairRequestDto(secret, deviceName))
        return http.call(host, port, HttpMethod.Post, "/v1/pair", body = body) {
            AccessToken(protocolJson.decodeFromString<PairResponseDto>(it).token)
        }
    }

    override suspend fun unpair(
        host: String,
        port: Int,
        token: AccessToken,
    ): Result<Unit> = http.call(host, port, HttpMethod.Delete, "/v1/clients/self", token = token) { }
}

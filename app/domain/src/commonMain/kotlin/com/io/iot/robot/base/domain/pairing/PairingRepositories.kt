package com.io.iot.robot.base.domain.pairing

import com.io.iot.robot.base.domain.robot.PairedRobot
import kotlinx.coroutines.flow.Flow

data class RobotInfo(
    val robotId: String,
    val name: String,
    val version: String,
    val protocol: Int,
    val pairingOpen: Boolean,
)

/** ログや例外の文に出さないため、文字列に変えても中身を見せない。 */
class AccessToken(
    val value: String,
) {
    override fun toString() = "AccessToken(***)"

    override fun equals(other: Any?) = other is AccessToken && other.value == value

    override fun hashCode() = value.hashCode()
}

/** 登録の受付（HTTP）。 */
interface PairingApi {
    suspend fun info(
        host: String,
        port: Int,
    ): Result<RobotInfo>

    suspend fun pair(
        host: String,
        port: Int,
        secret: String,
        deviceName: String,
    ): Result<AccessToken>

    suspend fun unpair(
        host: String,
        port: Int,
        token: AccessToken,
    ): Result<Unit>
}

interface PairedRobotStore {
    val robots: Flow<List<PairedRobot>>

    /** 保存した登録が壊れていて、空の状態から始めた。登録し直しを案内する。 */
    val damaged: Flow<Boolean>

    /** 書けなければ STORAGE_FAILED。 */
    suspend fun save(robot: PairedRobot): Result<Unit>

    suspend fun remove(robotId: String): Result<Unit>
}

interface TokenStore {
    /** 保存していなければ UNAUTHORIZED、復号できなければ SECRET_UNREADABLE。 */
    suspend fun load(robotId: String): Result<AccessToken>

    suspend fun save(
        robotId: String,
        token: AccessToken,
    ): Result<Unit>

    suspend fun remove(robotId: String): Result<Unit>
}

data class DiscoveredRobot(
    val name: String,
    val host: String,
    val port: Int,
)

/** 同じ Wi-Fi にいる機体。使えない端末では NOT_SUPPORTED を1回流す。 */
interface RobotDiscovery {
    fun discover(): Flow<Result<List<DiscoveredRobot>>>
}

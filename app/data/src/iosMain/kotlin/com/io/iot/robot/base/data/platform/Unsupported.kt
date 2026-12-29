package com.io.iot.robot.base.data.platform

import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.pairing.DiscoveredRobot
import com.io.iot.robot.base.domain.pairing.RobotDiscovery
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** iOS の Keychain は P5 で作る。例外にせず、画面に「まだ使えません」と出せる失敗を返す。 */
class UnsupportedTokenStore : TokenStore {
    override suspend fun load(robotId: String): Result<AccessToken> = robotFailure(RobotError.NOT_SUPPORTED)

    override suspend fun save(
        robotId: String,
        token: AccessToken,
    ): Result<Unit> = robotFailure(RobotError.NOT_SUPPORTED)

    // 保存できないので、消すものもない
    override suspend fun remove(robotId: String): Result<Unit> = Result.success(Unit)
}

/** iOS の mDNS は P5 で作る。 */
class UnsupportedRobotDiscovery : RobotDiscovery {
    override fun discover(): Flow<Result<List<DiscoveredRobot>>> = flowOf(robotFailure(RobotError.NOT_SUPPORTED))
}

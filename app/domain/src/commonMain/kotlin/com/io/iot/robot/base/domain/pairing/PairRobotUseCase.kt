package com.io.iot.robot.base.domain.pairing

import com.io.iot.robot.base.domain.action.ActionDraftStore
import com.io.iot.robot.base.domain.patrol.HistoryStore
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotConstants
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotError
import com.io.iot.robot.base.domain.robot.robotFailure

class PairRobotUseCase(
    private val api: PairingApi,
    private val robots: PairedRobotStore,
    private val tokens: TokenStore,
    private val deviceName: String,
) {
    suspend operator fun invoke(qrText: String): Result<PairedRobot> {
        val code = PairingCode.parse(qrText) ?: return robotFailure(RobotError.INVALID_QR)
        val info = api.info(code.host, code.port).getOrElse { return Result.failure(it) }
        return when {
            // 別の機体に秘密の値を送らない
            info.robotId != code.robotId -> robotFailure(RobotError.ROBOT_MISMATCH)

            info.protocol != RobotConstants.Protocol.VERSION -> robotFailure(RobotError.PROTOCOL_MISMATCH)

            else -> register(code, info)
        }
    }

    private suspend fun register(
        code: PairingCode,
        info: RobotInfo,
    ): Result<PairedRobot> {
        val token =
            api.pair(code.host, code.port, code.secret, deviceName).getOrElse { return Result.failure(it) }
        tokens.save(info.robotId, token).onFailure { failure ->
            // 使えないトークンを、本体に残さない
            api.unpair(code.host, code.port, token)
            return Result.failure(failure)
        }
        val robot = PairedRobot(robotId = info.robotId, name = info.name, host = code.host, port = code.port)
        robots.save(robot).onFailure { failure ->
            // 一覧に出せない登録を、本体にもこの端末にも残さない
            api.unpair(code.host, code.port, token)
            tokens.remove(info.robotId)
            return Result.failure(failure)
        }
        return Result.success(robot)
    }
}

class UnpairRobotUseCase(
    private val api: PairingApi,
    private val robots: PairedRobotStore,
    private val tokens: TokenStore,
    private val drafts: ActionDraftStore,
    private val history: HistoryStore,
) {
    /** 本体に届かなければ何も消さず、失敗を返す。 */
    suspend operator fun invoke(robot: PairedRobot): Result<Unit> {
        val token = tokens.load(robot.robotId)
        if (token.isSuccess) {
            val removed = api.unpair(robot.host, robot.port, token.getOrThrow())
            // 本体がもう知らないトークンなら、解除は済んでいる
            if (removed.isFailure && removed.robotError != RobotError.UNAUTHORIZED) {
                return removed
            }
        }
        return forget(robot)
    }

    /** 本体につながらないときに、この端末からだけ消す。 */
    suspend fun forget(robot: PairedRobot): Result<Unit> {
        // どれかが失敗しても、残りは消す
        val results =
            listOf(
                tokens.remove(robot.robotId),
                drafts.removeAll(robot.robotId),
                history.removeAll(robot.robotId),
                robots.remove(robot.robotId),
            )
        return results.firstOrNull { it.isFailure } ?: Result.success(Unit)
    }
}

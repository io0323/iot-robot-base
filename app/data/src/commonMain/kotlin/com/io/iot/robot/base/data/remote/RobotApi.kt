package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.robot.PairedRobot
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** 登録した機体への、トークンの付いた要求。 */
internal class RobotApi(
    private val http: RobotHttp,
    private val tokens: TokenStore,
    /** 一覧は 1 MB 近くになりうる。読む間に、緊急停止を送る画面のスレッドを止めない。 */
    private val dispatcher: CoroutineDispatcher,
) {
    suspend fun <T> call(
        robot: PairedRobot,
        method: HttpMethod,
        path: String,
        body: String? = null,
        read: (String) -> T,
    ): Result<T> = authorized(robot) { http.call(robot.host, robot.port, method, path, it, body, TIMEOUT_MS, read) }

    suspend fun download(
        robot: PairedRobot,
        path: String,
        maxBytes: Int,
    ): Result<ByteArray> = authorized(robot) { http.download(robot.host, robot.port, path, it, maxBytes) }

    private suspend fun <T> authorized(
        robot: PairedRobot,
        send: suspend (AccessToken) -> Result<T>,
    ): Result<T> =
        withContext(dispatcher) {
            tokens.load(robot.robotId).fold({ send(it) }, { Result.failure(it) })
        }

    private companion object {
        /** robot-api が behavior を待つ時間（store_result_timeout_ms）より長くし、失敗の理由を受け取る。 */
        const val TIMEOUT_MS = 8000L
    }
}

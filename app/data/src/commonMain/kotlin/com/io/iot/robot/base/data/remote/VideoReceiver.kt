package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotConstants.Protocol
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.VideoFrame
import com.io.iot.robot.base.domain.robot.robotError
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive

private const val NORMAL_CLOSURE = 1000

/** 映像の WebSocket の1接続。 */
interface VideoSocket {
    /** 次の1件。画像でないもの（pong）は空の配列、閉じていれば null。 */
    suspend fun receive(): ByteArray?

    suspend fun send(text: String)

    /** 相手が閉じたときのコード。分からなければ null。 */
    suspend fun closeCode(): Int?

    suspend fun close(code: Int)
}

fun interface VideoSocketFactory {
    /** つながらなければ例外を投げる。 */
    suspend fun open(
        endpoint: Endpoint,
        token: AccessToken,
    ): VideoSocket
}

/** 映像だけを受け取る。切れても、操作用の接続には触れない。 */
internal class VideoReceiver(
    private val sockets: VideoSocketFactory,
    private val endpoints: Endpoints,
    private val tokens: TokenStore,
    private val nowMs: () -> Long,
) {
    /** 集めている間だけ、つなぐ。 */
    fun frames(robot: PairedRobot): Flow<VideoFrame> =
        flow {
            var attempt = 0
            while (true) {
                when (receiveOnce(robot)) {
                    Ending.GIVE_UP -> {
                        return@flow
                    }

                    Ending.RECEIVED -> {
                        attempt = 0
                    }

                    Ending.NOTHING -> {}
                }
                delay(RETRY_MS[minOf(attempt, RETRY_MS.size - 1)])
                attempt++
            }
        }

    private enum class Ending { GIVE_UP, RECEIVED, NOTHING }

    private suspend fun FlowCollector<VideoFrame>.receiveOnce(robot: PairedRobot): Ending {
        val token = tokens.load(robot.robotId).getOrElse { return endingOf(Result.failure<Unit>(it).robotError) }
        // 操作用の接続と同じ判定。家の外のアドレスへは、トークンを送らない
        val endpoint =
            endpoints.find(robot.host, robot.port).getOrElse { return endingOf(Result.failure<Unit>(it).robotError) }
        val socket =
            try {
                withTimeoutOrNull(OPEN_TIMEOUT_MS) { sockets.open(endpoint, token) }
            } catch (_: Exception) {
                // 通信の部品が中で取り消された場合もここに来る。自分が取り消されたときだけ終わる
                currentCoroutineContext().ensureActive()
                null
            } ?: return Ending.NOTHING
        var received = false
        try {
            val closed =
                coroutineScope {
                    val pinging = launch { ping(socket) }
                    receiveAll(socket) {
                        received = true
                        emit(it)
                    }.also { pinging.cancel() }
                }
            if (closed && socket.closeCode() in GIVE_UP_CODES) return Ending.GIVE_UP
        } finally {
            withContext(NonCancellable) { socket.close(NORMAL_CLOSURE) }
        }
        return if (received) Ending.RECEIVED else Ending.NOTHING
    }

    /** 閉じられたら true、一定の時間なにも届かなければ false。 */
    private suspend fun receiveAll(
        socket: VideoSocket,
        onFrame: suspend (VideoFrame) -> Unit,
    ): Boolean {
        // 本体が起動し直すと、映像の接続も切れて、連番は最初に戻る。接続ごとに数え直す
        var last = -1L
        while (true) {
            // null は「閉じた」なので、時間切れの null と区別するために包む
            val received =
                withTimeoutOrNull(Protocol.APP_DISCONNECT_AFTER_MS.toLong()) { listOf(socket.receive()) }
                    ?: return false
            val frame = decodeVideoFrame(received.single() ?: return true)
            if (frame != null && frame.sequence > last && frame.fits()) {
                last = frame.sequence
                onFrame(frame)
            }
        }
    }

    private suspend fun ping(socket: VideoSocket) {
        try {
            while (true) {
                socket.send(encodeClientMessage(PingDto(Protocol.VERSION, JsonPrimitive(nowMs()))))
                delay(Protocol.PING_INTERVAL_MS.toLong())
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            // 送れないときは、受信の側が切断として扱う
        }
    }

    private fun endingOf(error: RobotError?): Ending =
        when (error) {
            RobotError.UNAUTHORIZED,
            RobotError.SECRET_UNREADABLE,
            RobotError.ADDRESS_NOT_ALLOWED,
            RobotError.NOT_SUPPORTED,
            -> Ending.GIVE_UP

            else -> Ending.NOTHING
        }

    private companion object {
        val RETRY_MS = longArrayOf(500, 1000, 2000, 4000, 5000)
        const val OPEN_TIMEOUT_MS = 5000L

        /** つなぎ直しても変わらないもの。操作用の接続の側が、理由を画面に出す。 */
        val GIVE_UP_CODES = setOf(Protocol.WS_CLOSE_UNAUTHORIZED, Protocol.WS_CLOSE_VERSION_MISMATCH)
    }
}

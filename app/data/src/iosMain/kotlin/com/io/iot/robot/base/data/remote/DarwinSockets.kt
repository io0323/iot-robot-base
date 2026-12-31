package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.data.tcp.robot_tcp_cancel
import com.io.iot.robot.base.data.tcp.robot_tcp_create
import com.io.iot.robot.base.data.tcp.robot_tcp_open
import com.io.iot.robot.base.data.tcp.robot_tcp_receive
import com.io.iot.robot.base.data.tcp.robot_tcp_send
import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.robot.RobotConstants.Protocol
import com.io.iot.robot.base.domain.robot.RobotConstants.Video
import io.ktor.http.websocket.websocketServerAccept
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readLine
import io.ktor.utils.io.writeFully
import io.ktor.websocket.ChannelOverflow
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.RawWebSocket
import io.ktor.websocket.WebSocketChannelsConfig
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.readBytes
import io.ktor.websocket.readReason
import io.ktor.websocket.readText
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSData
import platform.Foundation.create
import platform.posix.memcpy
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.random.Random

private const val OPEN_TIMEOUT_MS = 5000L
private const val CLOSE_WAIT_MS = 500L
private const val KEY_BYTES = 16
private const val BUFFER_BYTES = 65536

/** 読まれるのを待つフレームの数。 */
private const val WAITING_FRAMES = 1

/** 文に送った内容を入れない。 */
private class SocketException : Exception("the socket is closed")

/**
 * iOS の WebSocket。OS からは TCP だけを借り、フレームは Ktor の部品で読み書きする。
 *
 * OS の WebSocket の部品（NSURLSessionWebSocketTask）と、それを使う Ktor の部品は、閉じる合図を送らずに切ることがある。
 * 本体には通信断に見え、正常な切断と止まり方が変わる。Network の WebSocket は、断られると代理のサーバーへ
 * 要求を送り直すことがあり、トークンが漏れる。
 */
class DarwinControlSocketFactory : ControlSocketFactory {
    override suspend fun open(
        endpoint: Endpoint,
        token: AccessToken,
    ): ControlSocket = DarwinControlSocket(openSocket(endpoint, token, "/v1/control"))
}

class DarwinVideoSocketFactory : VideoSocketFactory {
    override suspend fun open(
        endpoint: Endpoint,
        token: AccessToken,
    ): VideoSocket = DarwinVideoSocket(openSocket(endpoint, token, "/v1/video"))
}

private suspend fun openSocket(
    endpoint: Endpoint,
    token: AccessToken,
    path: String,
): DarwinSocket {
    val socket = DarwinSocket(endpoint)
    var opened = false
    try {
        opened = withTimeoutOrNull(OPEN_TIMEOUT_MS) { socket.open(token, path) } != null
    } finally {
        // 途中でやめたときも、つながったまま残さない
        if (!opened) socket.cancel()
    }
    return if (opened) socket else throw SocketException()
}

@OptIn(ExperimentalForeignApi::class)
private class DarwinSocket(
    private val endpoint: Endpoint,
) {
    private val connection = robot_tcp_create(endpoint.address, endpoint.port.toString())
    private val fromRobot = ByteChannel()
    private val toRobot = ByteChannel()

    /** 相手が閉じたときのコード。通信断なら null。 */
    private val closed = CompletableDeferred<Int?>()

    // 拾わないと、通信の部品の中の例外でアプリが落ちる
    private val scope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, _ -> end(null) })
    private lateinit var frames: WebSocketSession

    /** こちらから閉じる合図を送ったか。2回は送らない。 */
    @Volatile
    private var closing = false

    suspend fun open(
        token: AccessToken,
        path: String,
    ) {
        val opened = CompletableDeferred<Boolean>()
        robot_tcp_open(connection) { opened.complete(it) }
        if (!opened.await()) throw SocketException()
        scope.launch { pumpFromRobot() }
        scope.launch { pumpToRobot() }
        shakeHands(token, path)
        frames = webSocket()
    }

    @OptIn(InternalAPI::class)
    private fun webSocket() =
        RawWebSocket(
            fromRobot,
            toRobot,
            // 超える長さは、中身を待たずに切断として扱う
            maxFrameSize = Video.MAX_FRAME_BYTES.toLong(),
            masking = true,
            coroutineContext = scope.coroutineContext,
            // 既定は上限がなく、読む側が遅いと溜まり続ける
            channelsConfig =
                WebSocketChannelsConfig().apply { incoming = bounded(WAITING_FRAMES, ChannelOverflow.SUSPEND) },
        )

    @OptIn(InternalAPI::class)
    private suspend fun shakeHands(
        token: AccessToken,
        path: String,
    ) {
        val key = Base64.encode(Random.nextBytes(KEY_BYTES))
        val request =
            listOf(
                "GET $path HTTP/1.1",
                "Host: ${endpoint.address}:${endpoint.port}",
                "Upgrade: websocket",
                "Connection: Upgrade",
                "Sec-WebSocket-Key: $key",
                "Sec-WebSocket-Version: 13",
                "Authorization: Bearer ${token.value}",
                "X-Protocol-Version: ${Protocol.VERSION}",
            )
        toRobot.writeFully(request.joinToString("\r\n", postfix = "\r\n\r\n").encodeToByteArray())
        toRobot.flush()
        val status = fromRobot.readLine()
        val headers =
            buildMap {
                while (true) {
                    val line = fromRobot.readLine() ?: throw SocketException()
                    if (line.isEmpty()) break
                    put(line.substringBefore(':').lowercase(), line.substringAfter(':').trim())
                }
            }
        val accepted = headers["sec-websocket-accept"] == websocketServerAccept(key)
        if (status?.split(' ')?.getOrNull(1) != "101" || !accepted) throw SocketException()
    }

    /** 読む側が遅ければ、受け取りも遅らせる。古い画像を溜めないため。 */
    private suspend fun pumpFromRobot() {
        val lengths = FrameLengthCheck()
        while (true) {
            val received = CompletableDeferred<Pair<NSData?, Boolean>>()
            robot_tcp_receive(connection) { data, ended -> received.complete(data to ended) }
            val (data, ended) = received.await()
            if (data != null) {
                val bytes = data.toByteArray()
                val accepted = lengths.accepted(bytes)
                fromRobot.writeFully(bytes, 0, accepted)
                fromRobot.flush()
                // 途中で終わらせるので、読む側には切断に見える
                if (accepted < bytes.size) break
            }
            if (ended) break
        }
        fromRobot.flushAndClose()
    }

    private suspend fun pumpToRobot() {
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val size = toRobot.readAvailable(buffer)
            if (size < 0) break
            val sent = CompletableDeferred<Boolean>()
            robot_tcp_send(connection, buffer.copyOf(size).toData()) { sent.complete(it) }
            if (!sent.await()) {
                // 送る側を待たせたままにしない
                toRobot.cancel(SocketException())
                break
            }
        }
    }

    /** 次の1件。閉じていれば null。 */
    suspend fun receive(): Frame? {
        while (true) {
            when (val frame = frames.incoming.receiveCatching().getOrNull()) {
                null -> {
                    end(null)
                    return null
                }

                is Frame.Close -> {
                    val reason = frame.readReason()
                    answerClose(reason)
                    end(reason?.code?.toInt())
                    return null
                }

                is Frame.Ping -> {
                    frames.outgoing.trySend(Frame.Pong(frame.readBytes()))
                }

                is Frame.Pong -> {}

                else -> {
                    return frame
                }
            }
        }
    }

    suspend fun send(text: String) = frames.send(Frame.Text(text))

    suspend fun closeCode(): Int? = withTimeoutOrNull(CLOSE_WAIT_MS) { closed.await() }

    /** 閉じる合図に、相手が答えるまで待つ。先に切ると、正常な切断と伝わらない。 */
    suspend fun close(code: Int) {
        try {
            withTimeoutOrNull(CLOSE_WAIT_MS) {
                if (!closed.isCompleted) {
                    sendClose(CloseReason(code.toShort(), ""))
                    // 読み残しがあると、相手の答えまで進まない
                    while (receive() != null) continue
                }
            }
        } finally {
            cancel()
        }
    }

    /** 届かなくても、相手が閉じたことは変わらない。 */
    private suspend fun answerClose(reason: CloseReason?) {
        if (closing) return
        try {
            withTimeoutOrNull(CLOSE_WAIT_MS) { sendClose(reason) }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
        }
    }

    private suspend fun sendClose(reason: CloseReason?) {
        closing = true
        frames.send(if (reason == null) Frame.Close() else Frame.Close(reason))
        frames.flush()
    }

    private fun end(code: Int?) {
        closed.complete(code)
        // 呼び出し側は、相手が閉じた接続を閉じないことがある
        cancel()
    }

    fun cancel() {
        closed.complete(null)
        robot_tcp_cancel(connection)
        scope.cancel()
    }
}

private class DarwinControlSocket(
    private val socket: DarwinSocket,
) : ControlSocket {
    override suspend fun receive(): String? {
        while (true) {
            val frame = socket.receive() ?: return null
            if (frame is Frame.Text) return frame.readText()
        }
    }

    override suspend fun send(text: String) = socket.send(text)

    override suspend fun closeCode(): Int? = socket.closeCode()

    override suspend fun close(code: Int) = socket.close(code)
}

private class DarwinVideoSocket(
    private val socket: DarwinSocket,
) : VideoSocket {
    override suspend fun receive(): ByteArray? = socket.receive()?.readBytes()

    override suspend fun send(text: String) = socket.send(text)

    override suspend fun closeCode(): Int? = socket.closeCode()

    override suspend fun close(code: Int) = socket.close(code)
}

@OptIn(ExperimentalForeignApi::class)
internal fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    val result = ByteArray(size)
    if (size > 0) {
        result.usePinned { memcpy(it.addressOf(0), bytes, length) }
    }
    return result
}

/** 空では呼ばない。 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun ByteArray.toData(): NSData = usePinned { NSData.create(bytes = it.addressOf(0), length = size.toULong()) }

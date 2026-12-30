package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.data.websocket.ROBOT_SOCKET_CUT
import com.io.iot.robot.base.data.websocket.ROBOT_SOCKET_EMPTY
import com.io.iot.robot.base.data.websocket.robot_socket_cancel
import com.io.iot.robot.base.data.websocket.robot_socket_create
import com.io.iot.robot.base.data.websocket.robot_socket_receive
import com.io.iot.robot.base.data.websocket.robot_socket_send_close
import com.io.iot.robot.base.data.websocket.robot_socket_send_text
import com.io.iot.robot.base.data.websocket.robot_socket_start
import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.robot.RobotConstants.Protocol
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSData
import platform.Network.nw_ws_opcode_close
import platform.Network.nw_ws_opcode_text
import platform.posix.memcpy

private const val OPEN_TIMEOUT_MS = 5000L
private const val CLOSE_WAIT_MS = 500L

/**
 * 同時に待ち受ける受信の数。
 *
 * OS は、待ち受けていない間に届いたものと閉じたコードを、切れたときに捨てる。続けて届いてから閉じられても残るようにする。
 */
private const val PENDING_RECEIVES = 32

/** 相手が閉じずに切れたことを表す番号。相手からは届かない。 */
private const val ABNORMAL_CLOSURE = 1006

/** 文に送った内容を入れない。 */
private class SocketException : Exception("the socket is closed")

/**
 * iOS の WebSocket。
 *
 * Ktor の iOS 用の部品と NSURLSessionWebSocketTask は、閉じる合図を送らずに切ることがある（後者は iOS 27 で確かめた）。
 * 本体には通信断に見え、正常な切断と止まり方が変わるので、Network の部品を直接使う。
 */
class DarwinControlSocketFactory : ControlSocketFactory {
    override suspend fun open(
        endpoint: Endpoint,
        token: AccessToken,
    ): ControlSocket = DarwinControlSocket(openSocket(endpoint, token, "/v1/control", Channel.UNLIMITED))
}

class DarwinVideoSocketFactory : VideoSocketFactory {
    // 新しい1枚だけを持つ。古い画像を溜めないため
    override suspend fun open(
        endpoint: Endpoint,
        token: AccessToken,
    ): VideoSocket = DarwinVideoSocket(openSocket(endpoint, token, "/v1/video", Channel.CONFLATED))
}

private suspend fun openSocket(
    endpoint: Endpoint,
    token: AccessToken,
    path: String,
    capacity: Int,
): DarwinSocket {
    val url = "ws://${endpoint.address}:${endpoint.port}$path"
    val socket = DarwinSocket(url, token, capacity)
    var opened = false
    try {
        opened = withTimeoutOrNull(OPEN_TIMEOUT_MS) { socket.open() } != null
    } finally {
        // 途中でやめたときも、つながったまま残さない
        if (!opened) socket.cancel()
    }
    return if (opened) socket else throw SocketException()
}

private class Message(
    val opcode: Int,
    val data: NSData?,
)

@OptIn(ExperimentalForeignApi::class)
private class DarwinSocket(
    url: String,
    token: AccessToken,
    capacity: Int,
) {
    private val connection =
        robot_socket_create(
            url,
            mapOf(
                "Authorization" to "Bearer ${token.value}",
                "X-Protocol-Version" to Protocol.VERSION.toString(),
            ),
        )
    private val opened = CompletableDeferred<Unit>()

    /** 相手が閉じたときのコード。通信断なら null。 */
    private val closed = CompletableDeferred<Int?>()
    private val incoming = Channel<Message>(capacity)
    private val sending = Mutex()

    /** 通知のキューでだけ変える。 */
    private var emptySeen = false

    suspend fun open() {
        // つなぐ前から待ち受ける。後にすると、つながってすぐ閉じられたときに、届いたものを失う
        repeat(PENDING_RECEIVES) { read() }
        robot_socket_start(connection) { ready ->
            // つながった後の切断は、閉じたコードが届くので、読む側で終わらせる
            if (ready) opened.complete(Unit) else opened.completeExceptionally(SocketException())
        }
        opened.await()
    }

    private fun read() {
        robot_socket_receive(connection) { opcode, closeCode, data ->
            when (opcode) {
                nw_ws_opcode_close -> {
                    opened.complete(Unit)
                    end(closeCode.takeIf { it != ABNORMAL_CLOSURE })
                }

                ROBOT_SOCKET_CUT -> {
                    end(null)
                }

                ROBOT_SOCKET_EMPTY -> {
                    // つなぐ前から待ち受けると、OS は中身より先に、空の終わりを1つ返す。切れたのは2つ目から
                    if (emptySeen) end(null)
                    emptySeen = true
                }

                else -> {
                    opened.complete(Unit)
                    incoming.trySend(Message(opcode, data))
                    read()
                }
            }
        }
    }

    private fun end(code: Int?) {
        closed.complete(code)
        incoming.close()
        // 呼び出し側は、相手が閉じた接続を閉じないことがある
        cancel()
    }

    suspend fun receive(): Message? = incoming.receiveCatching().getOrNull()

    suspend fun send(text: String) =
        sending.withLock {
            val sent = CompletableDeferred<Boolean>()
            robot_socket_send_text(connection, text) { sent.complete(it) }
            if (!sent.await()) throw SocketException()
        }

    suspend fun closeCode(): Int? = withTimeoutOrNull(CLOSE_WAIT_MS) { closed.await() }

    /** 閉じる合図を渡し終えるまで待つ。先に切ると、正常な切断と伝わらない。 */
    suspend fun close(code: Int) {
        try {
            withTimeoutOrNull(CLOSE_WAIT_MS) {
                sending.withLock {
                    val sent = CompletableDeferred<Boolean>()
                    robot_socket_send_close(connection, code) { sent.complete(it) }
                    sent.await()
                }
            }
        } finally {
            cancel()
        }
    }

    fun cancel() = robot_socket_cancel(connection)
}

private class DarwinControlSocket(
    private val socket: DarwinSocket,
) : ControlSocket {
    override suspend fun receive(): String? {
        while (true) {
            val message = socket.receive() ?: return null
            if (message.opcode == nw_ws_opcode_text) {
                return message.data
                    ?.toByteArray()
                    ?.decodeToString()
                    .orEmpty()
            }
        }
    }

    override suspend fun send(text: String) = socket.send(text)

    override suspend fun closeCode(): Int? = socket.closeCode()

    override suspend fun close(code: Int) = socket.close(code)
}

private class DarwinVideoSocket(
    private val socket: DarwinSocket,
) : VideoSocket {
    override suspend fun receive(): ByteArray? {
        val message = socket.receive() ?: return null
        return message.data?.toByteArray() ?: ByteArray(0)
    }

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

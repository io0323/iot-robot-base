package com.io.iot.robot.base.data.remote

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
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLSessionWebSocketCloseCode
import platform.Foundation.NSURLSessionWebSocketDelegateProtocol
import platform.Foundation.NSURLSessionWebSocketMessage
import platform.Foundation.NSURLSessionWebSocketTask
import platform.Foundation.setValue
import platform.darwin.NSObject
import platform.posix.memcpy

private const val OPEN_TIMEOUT_MS = 5000L
private const val CLOSE_WAIT_MS = 500L

/** 相手が閉じずに切れたことを表す番号。相手からは届かない。 */
private const val ABNORMAL_CLOSURE = 1006

/** 文に送った内容を入れない。 */
private class SocketException : Exception("the socket is closed")

/**
 * iOS の WebSocket。
 *
 * Ktor の iOS 用の部品は、閉じる合図を送り終える前に捨てることがある。
 * 本体には通信断に見え、正常な切断と止まり方が変わるので、OS の部品を直接使う。
 */
class DarwinControlSocketFactory : ControlSocketFactory {
    override suspend fun open(
        endpoint: Endpoint,
        token: AccessToken,
    ): ControlSocket = DarwinControlSocket(openSocket(endpoint, token, "/v1/control", readAhead = true))
}

class DarwinVideoSocketFactory : VideoSocketFactory {
    // 先へ読み進めない。古い画像を溜めないため
    override suspend fun open(
        endpoint: Endpoint,
        token: AccessToken,
    ): VideoSocket = DarwinVideoSocket(openSocket(endpoint, token, "/v1/video", readAhead = false))
}

private suspend fun openSocket(
    endpoint: Endpoint,
    token: AccessToken,
    path: String,
    readAhead: Boolean,
): DarwinSocket {
    val request = NSMutableURLRequest(NSURL(string = "ws://${endpoint.address}:${endpoint.port}$path"))
    request.setValue("Bearer ${token.value}", forHTTPHeaderField = "Authorization")
    request.setValue(Protocol.VERSION.toString(), forHTTPHeaderField = "X-Protocol-Version")
    val socket = DarwinSocket(request, readAhead)
    var opened = false
    try {
        opened = withTimeoutOrNull(OPEN_TIMEOUT_MS) { socket.open() } != null
    } finally {
        // 途中でやめたときも、つながったまま残さない
        if (!opened) socket.cancel()
    }
    return if (opened) socket else throw SocketException()
}

private class DarwinSocket(
    request: NSURLRequest,
    private val readAhead: Boolean,
) {
    private val events = SocketEvents()
    private val session =
        NSURLSession.sessionWithConfiguration(
            robotSessionConfiguration(),
            events,
            delegateQueue = null,
        )
    private val task: NSURLSessionWebSocketTask =
        session.webSocketTaskWithRequest(request).apply { maximumMessageSize = Long.MAX_VALUE }
    private val incoming = Channel<NSURLSessionWebSocketMessage>(Channel.UNLIMITED)
    private val sending = Mutex()

    suspend fun open() {
        task.resume()
        // 接続ごとに作るので、この接続が終わったら片づける
        session.finishTasksAndInvalidate()
        events.opened.await()
        read()
    }

    private fun read() {
        task.receiveMessageWithCompletionHandler { message, _ ->
            when {
                message == null -> {
                    incoming.close()
                }

                else -> {
                    incoming.trySend(message)
                    if (readAhead) read()
                }
            }
        }
    }

    suspend fun receive(): NSURLSessionWebSocketMessage? {
        val message = incoming.receiveCatching().getOrNull()
        if (message != null && !readAhead) read()
        return message
    }

    suspend fun send(text: String) =
        sending.withLock {
            val sent = CompletableDeferred<Boolean>()
            task.sendMessage(NSURLSessionWebSocketMessage(text)) { sent.complete(it == null) }
            if (!sent.await()) throw SocketException()
        }

    suspend fun closeCode(): Int? = withTimeoutOrNull(CLOSE_WAIT_MS) { events.closed.await() }

    /** 閉じる合図が相手に届くまで待つ。先に切ると、正常な切断と伝わらない。 */
    suspend fun close(code: Int) {
        try {
            withTimeoutOrNull(CLOSE_WAIT_MS) {
                sending.withLock { task.cancelWithCloseCode(code.toLong(), null) }
                events.closed.await()
            }
        } finally {
            cancel()
        }
    }

    fun cancel() = task.cancel()
}

/** 通知は、接続ごとに1つのキューへ順番に届く。 */
private class SocketEvents :
    NSObject(),
    NSURLSessionWebSocketDelegateProtocol {
    val opened = CompletableDeferred<Unit>()

    /** 相手が閉じたときのコード。通信断なら null。 */
    val closed = CompletableDeferred<Int?>()

    override fun URLSession(
        session: NSURLSession,
        webSocketTask: NSURLSessionWebSocketTask,
        didOpenWithProtocol: String?,
    ) {
        opened.complete(Unit)
    }

    override fun URLSession(
        session: NSURLSession,
        webSocketTask: NSURLSessionWebSocketTask,
        didCloseWithCode: NSURLSessionWebSocketCloseCode,
        reason: NSData?,
    ) {
        closed.complete(didCloseWithCode.toInt().takeIf { it != ABNORMAL_CLOSURE })
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didCompleteWithError: NSError?,
    ) {
        opened.completeExceptionally(SocketException())
        closed.complete(null)
    }

    // 転送先へトークンを送らない
    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        willPerformHTTPRedirection: NSHTTPURLResponse,
        newRequest: NSURLRequest,
        completionHandler: (NSURLRequest?) -> Unit,
    ) = completionHandler(null)
}

private class DarwinControlSocket(
    private val socket: DarwinSocket,
) : ControlSocket {
    override suspend fun receive(): String? {
        while (true) {
            val message = socket.receive() ?: return null
            message.string?.let { return it }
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

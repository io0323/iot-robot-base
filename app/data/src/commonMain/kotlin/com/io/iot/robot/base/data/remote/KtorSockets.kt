package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.robot.RobotConstants.Protocol
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

private const val CLOSE_WAIT_MS = 500L

class KtorControlSocketFactory(
    private val client: HttpClient,
) : ControlSocketFactory {
    override suspend fun open(
        endpoint: Endpoint,
        token: AccessToken,
    ): ControlSocket = KtorControlSocket(client.openSession(endpoint, token, "/v1/control"))
}

class KtorVideoSocketFactory(
    private val client: HttpClient,
) : VideoSocketFactory {
    override suspend fun open(
        endpoint: Endpoint,
        token: AccessToken,
    ): VideoSocket = KtorVideoSocket(client.openSession(endpoint, token, "/v1/video"))
}

/** トークンと版の渡し方を、2つの接続で同じにする。 */
private suspend fun HttpClient.openSession(
    endpoint: Endpoint,
    token: AccessToken,
    path: String,
): DefaultClientWebSocketSession =
    webSocketSession("ws://${endpoint.address}:${endpoint.port}$path") {
        header(HttpHeaders.Authorization, "Bearer ${token.value}")
        header("X-Protocol-Version", Protocol.VERSION.toString())
    }

private class KtorControlSocket(
    private val session: DefaultClientWebSocketSession,
) : ControlSocket {
    override suspend fun receive(): String? {
        while (true) {
            val frame = session.next() ?: return null
            if (frame is Frame.Text) {
                return frame.readText()
            }
        }
    }

    override suspend fun send(text: String) = session.send(Frame.Text(text))

    override suspend fun closeCode(): Int? = session.closeCode()

    override suspend fun close(code: Int) = session.closeWith(code)
}

private class KtorVideoSocket(
    private val session: DefaultClientWebSocketSession,
) : VideoSocket {
    override suspend fun receive(): ByteArray? {
        val frame = session.next() ?: return null
        return if (frame is Frame.Binary) frame.readBytes() else ByteArray(0)
    }

    override suspend fun send(text: String) = session.send(Frame.Text(text))

    override suspend fun closeCode(): Int? = session.closeCode()

    override suspend fun close(code: Int) = session.closeWith(code)
}

/** 通信断では、理由の例外とともに閉じる。どちらも「閉じた」として扱う。 */
private suspend fun DefaultClientWebSocketSession.next(): Frame? = incoming.receiveCatching().getOrNull()

private suspend fun DefaultClientWebSocketSession.closeCode(): Int? =
    withTimeoutOrNull(CLOSE_WAIT_MS) { awaitCloseReason() }?.code?.toInt()

/** 異常な切断では、理由の代わりに例外で終わる。 */
private suspend fun DefaultClientWebSocketSession.awaitCloseReason(): CloseReason? =
    try {
        closeReason.await()
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

private suspend fun DefaultClientWebSocketSession.closeWith(code: Int) {
    withTimeoutOrNull(CLOSE_WAIT_MS) {
        close(CloseReason(code.toShort(), ""))
        // 閉じる合図が相手に届くまで待つ。先に切ると、正常な切断と伝わらない
        awaitCloseReason()
    }
    cancel()
}

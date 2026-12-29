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
import io.ktor.websocket.readText
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

class KtorControlSocketFactory(
    private val client: HttpClient,
) : ControlSocketFactory {
    override suspend fun open(
        endpoint: Endpoint,
        token: AccessToken,
    ): ControlSocket =
        KtorControlSocket(
            client.webSocketSession("ws://${endpoint.address}:${endpoint.port}/v1/control") {
                header(HttpHeaders.Authorization, "Bearer ${token.value}")
                header("X-Protocol-Version", Protocol.VERSION.toString())
            },
        )
}

private class KtorControlSocket(
    private val session: DefaultClientWebSocketSession,
) : ControlSocket {
    override suspend fun receive(): String? {
        while (true) {
            // 通信断では、理由の例外とともに閉じる。どちらも「閉じた」として扱う
            val frame = session.incoming.receiveCatching().getOrNull() ?: return null
            if (frame is Frame.Text) {
                return frame.readText()
            }
        }
    }

    override suspend fun send(text: String) = session.send(Frame.Text(text))

    override suspend fun closeCode(): Int? =
        withTimeoutOrNull(CLOSE_WAIT_MS) { closeReason() }?.code?.toInt()

    /** 異常な切断では、理由の代わりに例外で終わる。 */
    private suspend fun closeReason(): CloseReason? =
        try {
            session.closeReason.await()
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }

    override suspend fun close(code: Int) {
        withTimeoutOrNull(CLOSE_WAIT_MS) {
            session.close(CloseReason(code.toShort(), ""))
            // 閉じる合図が相手に届くまで待つ。先に切ると、正常な切断と伝わらない
            closeReason()
        }
        session.cancel()
    }

    private companion object {
        const val CLOSE_WAIT_MS = 500L
    }
}

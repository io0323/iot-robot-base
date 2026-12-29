package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.pairing.AccessToken

/** 操作用の WebSocket の1接続。 */
interface ControlSocket {
    /** 次の1件。閉じていれば null。 */
    suspend fun receive(): String?

    suspend fun send(text: String)

    /** 相手が閉じたときのコード。分からなければ null。 */
    suspend fun closeCode(): Int?

    suspend fun close(code: Int)
}

fun interface ControlSocketFactory {
    /** つながらなければ例外を投げる。 */
    suspend fun open(
        endpoint: Endpoint,
        token: AccessToken,
    ): ControlSocket
}

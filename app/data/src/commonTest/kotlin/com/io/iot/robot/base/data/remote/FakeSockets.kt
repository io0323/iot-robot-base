package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class FakeSocket : ControlSocket {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    private var code: Int? = null
    val sent = mutableListOf<JsonObject>()
    var closedWith: Int? = null

    /** 送信を止める。null なら止めない。 */
    var gate: Channel<Unit>? = null

    val types get() = sent.map { it.getValue("type").jsonPrimitive.content }

    fun ofType(type: String) = sent.filter { it.getValue("type").jsonPrimitive.content == type }

    fun give(text: String) {
        incoming.trySend(text)
    }

    fun giveStatus(vararg changes: Pair<String, String>) {
        val vector = Json.parseToJsonElement(ProtocolVectors.all.getValue("ws/status")).jsonObject
        val valid = vector.getValue("valid") as kotlinx.serialization.json.JsonArray
        val message =
            valid
                .first()
                .jsonObject
                .getValue("message")
                .jsonObject
        give(JsonObject(message + changes.map { it.first to JsonPrimitive(it.second) }).toString())
    }

    fun ack(
        id: String,
        error: String? = null,
    ) {
        val detail = error?.let { """{"code":"$it","message":"m"}""" }
        give("""{"v":1,"type":"ack","request_id":"$id","ok":${error == null},"error":$detail}""")
    }

    fun closeByRobot(code: Int?) {
        this.code = code
        incoming.close()
    }

    override suspend fun receive(): String? = incoming.receiveCatching().getOrNull()

    override suspend fun send(text: String) {
        sent += Json.parseToJsonElement(text).jsonObject
        gate?.receive()
    }

    override suspend fun closeCode(): Int? = code

    override suspend fun close(code: Int) {
        closedWith = code
        incoming.close()
    }
}

internal class FakeTokens(
    private val token: Result<AccessToken> = Result.success(AccessToken("token")),
) : TokenStore {
    override suspend fun load(robotId: String) = token

    override suspend fun save(
        robotId: String,
        token: AccessToken,
    ): Result<Unit> = robotFailure(RobotError.UNKNOWN)

    override suspend fun remove(robotId: String) = Result.success(Unit)
}

package com.io.iot.robot.base.data.remote

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@OptIn(ExperimentalSerializationApi::class)
internal val protocolJson =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

/** 読めないメッセージは null にする。1件の誤りで、接続の処理を止めない。 */
internal fun decodeRobotMessage(text: String): RobotMessage? =
    try {
        protocolJson.decodeFromString<RobotMessage>(text)
    } catch (_: SerializationException) {
        null
    }

internal fun encodeClientMessage(message: ClientMessage): String =
    protocolJson.encodeToString(ClientMessage.serializer(), message)

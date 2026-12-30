package com.io.iot.robot.base.data.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

/** アプリから本体へ送るメッセージ。 */
@Serializable
internal sealed interface ClientMessage

@Serializable
@SerialName("drive")
internal data class DriveDto(
    val v: Int? = null,
    val seq: Long,
    @SerialName("linear_mps") val linearMps: Double,
    @SerialName("angular_rps") val angularRps: Double,
    @SerialName("ttl_ms") val ttlMs: Int,
) : ClientMessage

@Serializable
@SerialName("head")
internal data class HeadDto(
    val v: Int? = null,
    val seq: Long,
    @SerialName("pan_deg") val panDeg: Double,
    @SerialName("tilt_deg") val tiltDeg: Double,
) : ClientMessage

@Serializable
@SerialName("control.acquire")
internal data class ControlAcquireDto(
    val v: Int? = null,
    @SerialName("request_id") val requestId: String,
) : ClientMessage

@Serializable
@SerialName("control.release")
internal data class ControlReleaseDto(
    val v: Int? = null,
    @SerialName("request_id") val requestId: String,
) : ClientMessage

@Serializable
@SerialName("mode.start")
internal data class ModeStartDto(
    val v: Int? = null,
    @SerialName("request_id") val requestId: String,
    val mode: String,
    @SerialName("action_id") val actionId: String? = null,
    @SerialName("route_revision") val routeRevision: Int? = null,
) : ClientMessage

@Serializable
@SerialName("mode.stop")
internal data class ModeStopDto(
    val v: Int? = null,
    @SerialName("request_id") val requestId: String,
) : ClientMessage

@Serializable
@SerialName("safety.estop")
internal data class SafetyEstopDto(
    val v: Int? = null,
    @SerialName("request_id") val requestId: String,
) : ClientMessage

@Serializable
@SerialName("safety.ack")
internal data class SafetyAckDto(
    val v: Int? = null,
    @SerialName("request_id") val requestId: String,
    val reasons: List<String>,
) : ClientMessage

@Serializable
@SerialName("safety.release")
internal data class SafetyReleaseDto(
    val v: Int? = null,
    @SerialName("request_id") val requestId: String,
) : ClientMessage

@Serializable
@SerialName("ping")
internal data class PingDto(
    val v: Int? = null,
    val t: JsonPrimitive,
) : ClientMessage

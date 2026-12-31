package com.io.iot.robot.base.data.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

/** 本体からアプリへ届くメッセージ。列挙の値は、知らない値でも読めるように文字列で受ける。 */
@Serializable
internal sealed interface RobotMessage

@Serializable
@SerialName("status")
internal data class StatusDto(
    val v: Int,
    val seq: Long,
    val mode: String,
    val safety: String,
    val reasons: List<String>,
    val allow: AllowDto,
    @SerialName("battery_v") val batteryV: Double? = null,
    @SerialName("battery_level") val batteryLevel: String,
    @SerialName("speed_mps") val speedMps: Double? = null,
    @SerialName("pan_deg") val panDeg: Double? = null,
    @SerialName("tilt_deg") val tiltDeg: Double? = null,
    val controller: String,
    val patrol: PatrolDto? = null,
    @SerialName("max_linear_mps") val maxLinearMps: Double,
    /** 前の版の本体は送らない。 */
    val cliffs: List<String>? = null,
) : RobotMessage

@Serializable
internal data class AllowDto(
    val forward: Boolean,
    val backward: Boolean,
    val rotate: Boolean,
    @SerialName("limit_mps") val limitMps: Double,
)

@Serializable
internal data class PatrolDto(
    @SerialName("run_id") val runId: String,
    val phase: String,
    val index: Int,
    val total: Int,
    @SerialName("waypoint_name") val waypointName: String,
)

@Serializable
@SerialName("event")
internal data class EventDto(
    val v: Int,
    @SerialName("at_ms") val atMs: Long,
    val kind: String,
    val code: String? = null,
    val detail: String? = null,
) : RobotMessage

@Serializable
@SerialName("ack")
internal data class AckDto(
    val v: Int,
    @SerialName("request_id") val requestId: String? = null,
    val ok: Boolean,
    val error: ErrorDto? = null,
) : RobotMessage

/** `t` は送った値がそのまま返るため、数値の書き方を変えずに持つ。 */
@Serializable
@SerialName("pong")
internal data class PongDto(
    val v: Int,
    val t: JsonPrimitive,
) : RobotMessage

@Serializable
internal data class ErrorDto(
    val code: String,
    val message: String,
    @SerialName("request_id") val requestId: String? = null,
    val path: String? = null,
)

@Serializable
internal data class InfoDto(
    @SerialName("robot_id") val robotId: String,
    val name: String,
    val version: String,
    val protocol: Int,
    @SerialName("pairing_open") val pairingOpen: Boolean,
)

/** 秘密の値を持つので、文字列に変えても中身を見せない。 */
@Serializable
internal data class PairRequestDto(
    val secret: String,
    @SerialName("device_name") val deviceName: String,
) {
    override fun toString() = "PairRequestDto(***)"
}

@Serializable
internal data class PairResponseDto(
    @SerialName("client_id") val clientId: String,
    val token: String,
) {
    override fun toString() = "PairResponseDto(***)"
}

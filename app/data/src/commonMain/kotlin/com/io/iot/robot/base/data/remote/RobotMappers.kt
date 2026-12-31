package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.drive.DriveCommand
import com.io.iot.robot.base.domain.drive.HeadCommand
import com.io.iot.robot.base.domain.robot.Allow
import com.io.iot.robot.base.domain.robot.BatteryLevel
import com.io.iot.robot.base.domain.robot.CliffPosition
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.PatrolPhase
import com.io.iot.robot.base.domain.robot.PatrolProgress
import com.io.iot.robot.base.domain.robot.RobotConstants
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotEvent
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.RobotStatus
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.domain.robot.robotFailure

private const val VERSION = RobotConstants.Protocol.VERSION

internal inline fun <reified T : Enum<T>> parse(
    name: String,
    unknown: T,
): T = enumValues<T>().firstOrNull { it.name == name } ?: unknown

internal fun StatusDto.toDomain() =
    RobotStatus(
        mode = parse(mode, Mode.UNKNOWN),
        safety = parse(safety, SafetyState.UNKNOWN),
        reasons = reasons.map { parse(it, StopReason.UNKNOWN) }.toSet(),
        allow = Allow(allow.forward, allow.backward, allow.rotate, allow.limitMps),
        batteryLevel = parse(batteryLevel.uppercase(), BatteryLevel.UNKNOWN),
        batteryVolts = batteryV,
        headPanDeg = panDeg,
        headTiltDeg = tiltDeg,
        // 知らない値を「自分が操縦中」とみなさない
        controller = parse(controller.uppercase(), Controller.OTHER),
        patrol = patrol?.toDomain(),
        maxLinearMps = maxLinearMps,
        cliffs =
            cliffs
                .orEmpty()
                .mapNotNull { name ->
                    CliffPosition.entries.find { it.name == name.uppercase() }
                }.toSet(),
    )

private fun PatrolDto.toDomain() =
    PatrolProgress(
        runId = runId,
        phase = parse(phase.uppercase(), PatrolPhase.UNKNOWN),
        index = index,
        total = total,
        waypointName = waypointName,
    )

internal fun EventDto.toDomain() = RobotEvent(atMs = atMs, kind = kind, code = code, detail = detail)

internal fun ErrorDto.toRobotError(): RobotError = parse(code, RobotError.UNKNOWN)

internal fun AckDto.toResult(): Result<Unit> =
    if (ok) Result.success(Unit) else robotFailure(error?.toRobotError() ?: RobotError.UNKNOWN)

internal fun DriveCommand.toDto(seq: Long) =
    DriveDto(
        v = VERSION,
        seq = seq,
        linearMps = linearMps,
        angularRps = angularRps,
        ttlMs = RobotConstants.Drive.TTL_MAX_MS,
    )

internal fun HeadCommand.toDto(seq: Long) = HeadDto(v = VERSION, seq = seq, panDeg = panDeg, tiltDeg = tiltDeg)

internal fun RobotRequest.toDto(): ClientMessage =
    when (this) {
        is RobotRequest.AcquireControl -> ControlAcquireDto(VERSION, requestId)
        is RobotRequest.ReleaseControl -> ControlReleaseDto(VERSION, requestId)
        is RobotRequest.StartMode -> ModeStartDto(VERSION, requestId, mode.name, actionId, routeRevision)
        is RobotRequest.StopMode -> ModeStopDto(VERSION, requestId)
        is RobotRequest.EmergencyStop -> SafetyEstopDto(VERSION, requestId)
        is RobotRequest.AcknowledgeStop -> SafetyAckDto(VERSION, requestId, reasons.map { it.name })
        is RobotRequest.ReleaseEmergencyStop -> SafetyReleaseDto(VERSION, requestId)
    }

package com.io.iot.robot.base.presentation

import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.patrol.CachedRun
import com.io.iot.robot.base.domain.patrol.MissReason
import com.io.iot.robot.base.domain.patrol.PatrolRun
import com.io.iot.robot.base.domain.patrol.PatrolVisit
import com.io.iot.robot.base.domain.patrol.Route
import com.io.iot.robot.base.domain.patrol.RouteHome
import com.io.iot.robot.base.domain.patrol.RunDetails
import com.io.iot.robot.base.domain.patrol.RunResult
import com.io.iot.robot.base.domain.patrol.Waypoint
import com.io.iot.robot.base.domain.robot.PatrolPhase
import com.io.iot.robot.base.domain.robot.PatrolProgress
import com.io.iot.robot.base.domain.robot.RobotEvent
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

internal val warn = ActionDefinition("warn", "警告する", 1000)

internal fun waypoint(
    id: String,
    name: String,
    markerId: Int,
) = Waypoint(id, name, markerId, null, null, null, null, "warn")

/** 出発点と2つの地点。 */
internal val sampleRoute =
    Route(
        revision = 3,
        home = RouteHome("出発点", 0),
        waypoints =
            listOf(
                waypoint("a", "玄関", 1).copy(tempMin = 5.0, tempMax = 30.0),
                waypoint("b", "キッチン", 2).copy(humidMax = 70.0),
            ),
    )

internal fun progress(
    index: Int = 1,
    phase: PatrolPhase = PatrolPhase.OUTBOUND,
    runId: String = "run-1",
) = PatrolProgress(runId, phase, index, 2, if (index == 1) "玄関" else "キッチン")

internal fun visit(
    seq: Int,
    reason: MissReason? = null,
) = PatrolVisit(
    id = "visit-$seq",
    seq = seq,
    waypointName = if (seq == 0) "玄関" else "キッチン",
    markerId = seq + 1,
    reached = reason == null,
    reason = reason,
    tempC = if (reason == null) 24.5 else null,
    humidPct = if (reason == null) 48.0 else null,
    abnormal = false,
    photoId = if (reason == null) "photo-$seq" else null,
    visitedAtMs = 1_798_540_100_000 + seq * 60_000,
)

internal fun run(
    id: String = "run-1",
    result: RunResult? = RunResult.COMPLETED,
    visits: List<PatrolVisit> = listOf(visit(0), visit(1)),
    clockSynced: Boolean = true,
    earlyReturn: Boolean = false,
) = RunDetails(
    PatrolRun(
        id = id,
        startedAtMs = 1_798_540_000_000,
        endedAtMs = 1_798_540_200_000.takeIf { result != null },
        durationMs = 200_000L.takeIf { result != null },
        result = result,
        earlyReturn = earlyReturn,
        clockSynced = clockSynced,
    ),
    visits,
)

internal fun RunDetails.withPhotos(vararg ids: String) = CachedRun(this, ids.toSet())

internal fun finished(
    runId: String = "run-1",
    code: String = "completed",
) = RobotEvent(0, "patrol.finished", code, runId)

/** 部屋を写したように見せる、写真の代わり。 */
internal fun sampleJpeg(): ByteArray {
    val image = BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB)
    val canvas = image.createGraphics()
    canvas.color = Color(0xCFD8DC)
    canvas.fillRect(0, 0, 640, 480)
    canvas.color = Color(0x8D6E63)
    canvas.fillRect(0, 320, 640, 160)
    canvas.color = Color.WHITE
    canvas.fillRect(270, 160, 100, 100)
    canvas.color = Color.BLACK
    canvas.fillRect(285, 175, 70, 70)
    canvas.dispose()
    return ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
}

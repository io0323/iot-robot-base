package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.patrol.MissReason
import com.io.iot.robot.base.domain.patrol.PatrolRun
import com.io.iot.robot.base.domain.patrol.PatrolVisit
import com.io.iot.robot.base.domain.patrol.Route
import com.io.iot.robot.base.domain.patrol.RouteHome
import com.io.iot.robot.base.domain.patrol.RunDetails
import com.io.iot.robot.base.domain.patrol.RunPage
import com.io.iot.robot.base.domain.patrol.RunResult
import com.io.iot.robot.base.domain.patrol.Waypoint
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class RouteDto(
    @Serializable(StrictInt::class) val revision: Int,
    val home: HomeDto?,
    val waypoints: List<WaypointDto>,
)

@Serializable
internal data class HomeDto(
    val name: String,
    @SerialName("marker_id") @Serializable(StrictInt::class) val markerId: Int,
)

@Serializable
internal data class WaypointDto(
    val id: String,
    val name: String,
    @SerialName("marker_id") @Serializable(StrictInt::class) val markerId: Int,
    @SerialName("temp_min") @Serializable(StrictDouble::class) val tempMin: Double?,
    @SerialName("temp_max") @Serializable(StrictDouble::class) val tempMax: Double?,
    @SerialName("humid_min") @Serializable(StrictDouble::class) val humidMin: Double?,
    @SerialName("humid_max") @Serializable(StrictDouble::class) val humidMax: Double?,
    @SerialName("warn_action_id") val warnActionId: String,
)

@Serializable
internal data class RouteSavedDto(
    @Serializable(StrictInt::class) val revision: Int,
)

/** 値のない項目も null と書く。省くと、本体が 422 で断る。 */
private val routeJson = Json(protocolJson) { explicitNulls = true }

internal fun encodeRoute(route: Route): String = routeJson.encodeToString(RouteDto.serializer(), route.toDto())

internal fun decodeRoute(text: String): Route = protocolJson.decodeFromString<RouteDto>(text).toDomain()

private fun Route.toDto() =
    RouteDto(
        revision = revision,
        home = home?.let { HomeDto(it.name, it.markerId) },
        waypoints =
            waypoints.map {
                WaypointDto(
                    id = it.id,
                    name = it.name,
                    markerId = it.markerId,
                    tempMin = it.tempMin,
                    tempMax = it.tempMax,
                    humidMin = it.humidMin,
                    humidMax = it.humidMax,
                    warnActionId = it.warnActionId,
                )
            },
    )

private fun RouteDto.toDomain() =
    Route(
        revision = revision,
        home = home?.let { RouteHome(it.name, it.markerId) },
        waypoints =
            waypoints.map {
                Waypoint(
                    id = it.id,
                    name = it.name,
                    markerId = it.markerId,
                    tempMin = it.tempMin,
                    tempMax = it.tempMax,
                    humidMin = it.humidMin,
                    humidMax = it.humidMax,
                    warnActionId = it.warnActionId,
                )
            },
    )

@Serializable
internal data class RunsDto(
    val runs: List<RunDto>,
    val next: String? = null,
)

@Serializable
internal data class RunDto(
    val id: String,
    @SerialName("started_at") val startedAt: Long,
    @SerialName("ended_at") val endedAt: Long? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
    val result: String? = null,
    @SerialName("early_return") val earlyReturn: Boolean,
    @SerialName("clock_synced") val clockSynced: Boolean,
    /** 一覧にはなく、1回分を読んだときだけある。 */
    val visits: List<VisitDto>? = null,
)

@Serializable
internal data class VisitDto(
    val id: String,
    val seq: Int,
    @SerialName("waypoint_name") val waypointName: String,
    @SerialName("marker_id") val markerId: Int,
    val result: String,
    val reason: String? = null,
    @SerialName("temp_c") val tempC: Double? = null,
    @SerialName("humid_pct") val humidPct: Double? = null,
    val abnormal: Boolean,
    @SerialName("photo_id") val photoId: String? = null,
    @SerialName("visited_at") val visitedAt: Long,
)

internal fun RunsDto.toDomain() = RunPage(runs.map { it.toDomain() }, next)

internal fun RunDto.toDomain() =
    PatrolRun(
        id = id,
        startedAtMs = startedAt,
        endedAtMs = endedAt,
        durationMs = durationMs,
        result = result?.let { parse(it.uppercase(), RunResult.UNKNOWN) },
        earlyReturn = earlyReturn,
        clockSynced = clockSynced,
    )

internal fun RunDto.toDetails() = RunDetails(toDomain(), visits.orEmpty().map { it.toDomain() })

private fun VisitDto.toDomain() =
    PatrolVisit(
        id = id,
        seq = seq,
        waypointName = waypointName,
        markerId = markerId,
        // 知らない値を「着いた」とみなさない
        reached = result == "reached",
        reason = reason?.let { parse(it.uppercase(), MissReason.UNKNOWN) },
        tempC = tempC,
        humidPct = humidPct,
        abnormal = abnormal,
        photoId = photoId,
        visitedAtMs = visitedAt,
    )

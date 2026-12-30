package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.action.isActionId
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.patrol.HistoryApi
import com.io.iot.robot.base.domain.patrol.PhotoLimit
import com.io.iot.robot.base.domain.patrol.Route
import com.io.iot.robot.base.domain.patrol.RouteApi
import com.io.iot.robot.base.domain.patrol.RunDetails
import com.io.iot.robot.base.domain.patrol.RunPage
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotConstants.Patrol
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** 巡回の設定、履歴、写真。 */
class PatrolHttpApi(
    http: RobotHttp,
    tokens: TokenStore,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val maxPhotoBytes: Int = PhotoLimit.ONE_BYTES,
) : RouteApi,
    HistoryApi {
    private val api = RobotApi(http, tokens, dispatcher)

    override suspend fun load(robot: PairedRobot): Result<Route> =
        api.call(robot, HttpMethod.Get, "/v1/route", read = ::decodeRoute)

    override suspend fun save(
        robot: PairedRobot,
        route: Route,
    ): Result<Int> =
        api.call(robot, HttpMethod.Put, "/v1/route", encodeRoute(route)) {
            protocolJson.decodeFromString<RouteSavedDto>(it).revision
        }

    override suspend fun runs(
        robot: PairedRobot,
        before: String?,
    ): Result<RunPage> =
        withId(before ?: ANY) {
            val from = if (before == null) "" else "&before=$before"
            api.call(robot, HttpMethod.Get, "/v1/runs?limit=${Patrol.RUNS_PAGE_MAX}$from") {
                protocolJson.decodeFromString<RunsDto>(it).toDomain()
            }
        }

    override suspend fun run(
        robot: PairedRobot,
        runId: String,
    ): Result<RunDetails> =
        withId(runId) {
            api.call(robot, HttpMethod.Get, "/v1/runs/$runId") {
                protocolJson.decodeFromString<RunDto>(it).toDetails()
            }
        }

    override suspend fun photo(
        robot: PairedRobot,
        photoId: String,
    ): Result<ByteArray> = withId(photoId) { api.download(robot, "/v1/photos/$photoId", maxPhotoBytes) }

    override suspend fun deleteAll(robot: PairedRobot): Result<Unit> =
        api.call(robot, HttpMethod.Delete, "/v1/runs") { }

    /** 斜線や点を含む id は、別のパスを指しうる。巡回と写真の id も、アクションと同じ文字だけでできている。 */
    private suspend fun <T> withId(
        id: String,
        send: suspend () -> Result<T>,
    ): Result<T> = if (isActionId(id)) send() else robotFailure(RobotError.INVALID_REQUEST)

    private companion object {
        const val ANY = "any"
    }
}

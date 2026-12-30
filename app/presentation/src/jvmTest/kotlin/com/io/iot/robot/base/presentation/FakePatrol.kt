package com.io.iot.robot.base.presentation

import com.io.iot.robot.base.domain.patrol.CachedHistory
import com.io.iot.robot.base.domain.patrol.CachedRun
import com.io.iot.robot.base.domain.patrol.HistoryApi
import com.io.iot.robot.base.domain.patrol.HistoryStore
import com.io.iot.robot.base.domain.patrol.MissingPhoto
import com.io.iot.robot.base.domain.patrol.Route
import com.io.iot.robot.base.domain.patrol.RouteApi
import com.io.iot.robot.base.domain.patrol.RunDetails
import com.io.iot.robot.base.domain.patrol.RunPage
import com.io.iot.robot.base.domain.patrol.SyncStart
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/** 本体の巡回の設定。answer で、失敗と遅れを作る。 */
internal class FakeRoutes(
    var saved: Route = Route.EMPTY,
) : RouteApi {
    var answer: suspend () -> Result<Unit> = { Result.success(Unit) }

    var loadCount = 0

    override suspend fun load(robot: PairedRobot): Result<Route> {
        loadCount++
        return answer().map { saved }
    }

    override suspend fun save(
        robot: PairedRobot,
        route: Route,
    ): Result<Int> {
        answer().onFailure { return Result.failure(it) }
        if (!route.sameAs(saved)) {
            if (route.revision != saved.revision) {
                return robotFailure(RobotError.REVISION_CONFLICT)
            }
            saveFromAnother(route)
        }
        return Result.success(saved.revision)
    }

    fun saveFromAnother(route: Route) {
        saved = route.copy(revision = saved.revision + 1)
    }
}

/** 本体の履歴と、端末の写し。 */
internal class FakeHistory :
    HistoryApi,
    HistoryStore {
    /** 新しい順。 */
    val onRobot = mutableListOf<RunDetails>()
    val cached = MutableStateFlow<Map<String, CachedHistory>>(emptyMap())
    var jpeg = ByteArray(10)
    val removed = mutableListOf<String>()
    var opened = emptySet<String>()
    var answer: suspend (String) -> Result<Unit> = { Result.success(Unit) }

    fun cache(
        runs: List<CachedRun>,
        syncedAtMs: Long? = 1_798_542_000_000,
    ) {
        cached.value += robot.robotId to CachedHistory(runs, syncedAtMs)
    }

    override suspend fun runs(
        robot: PairedRobot,
        before: String?,
    ) = answer("runs").map { RunPage(onRobot.map { it.run }, next = null) }

    override suspend fun run(
        robot: PairedRobot,
        runId: String,
    ): Result<RunDetails> {
        answer("run").onFailure { return Result.failure(it) }
        return onRobot.firstOrNull { it.run.id == runId }?.let { Result.success(it) }
            ?: robotFailure(RobotError.NOT_FOUND)
    }

    override suspend fun photo(
        robot: PairedRobot,
        photoId: String,
    ) = answer("photo").map { jpeg }

    override suspend fun deleteAll(robot: PairedRobot) = answer("delete").onSuccess { onRobot.clear() }

    override fun history(robotId: String): Flow<CachedHistory> = cached.map { it[robotId] ?: CachedHistory() }

    override val photoBytes = MutableStateFlow(0L)

    override suspend fun startSync(robotId: String) = Result.success(SyncStart(emptySet(), 1))

    override suspend fun savePage(
        robotId: String,
        firstOrder: Long,
        runIds: List<String>,
        changed: List<RunDetails>,
    ): Result<Unit> {
        val before = cached.value[robotId] ?: CachedHistory()
        val photos = before.runs.associate { it.details.run.id to it.photoIds }
        cache(changed.map { CachedRun(it, photos[it.run.id].orEmpty()) }, before.syncedAtMs)
        return Result.success(Unit)
    }

    override suspend fun finishSync(
        robotId: String,
        runIds: Set<String>,
    ): Result<Unit> {
        cache(
            cached.value[robotId]
                ?.runs
                .orEmpty()
                .filter { it.details.run.id in runIds },
        )
        return Result.success(Unit)
    }

    override suspend fun missingPhotos(robotId: String): Result<List<MissingPhoto>> =
        Result.success(
            cached.value[robotId]?.runs.orEmpty().flatMap { run ->
                run.details.visits
                    .filter { it.photoId != null && it.photoId !in run.photoIds }
                    .map { MissingPhoto(it.photoId!!, it.visitedAtMs) }
            },
        )

    override suspend fun photoBytesSince(takenAtMs: Long) = Result.success(0L)

    override suspend fun savePhoto(
        robotId: String,
        photo: MissingPhoto,
        jpeg: ByteArray,
    ): Result<Unit> {
        val now = cached.value.getValue(robotId)
        val runs =
            now.runs.map { run ->
                val has = run.details.visits.any { it.photoId == photo.photoId }
                if (has) run.copy(photoIds = run.photoIds + photo.photoId) else run
            }
        cache(runs, now.syncedAtMs)
        photoBytes.value += jpeg.size
        return Result.success(Unit)
    }

    override suspend fun photo(
        robotId: String,
        photoId: String,
    ): Result<ByteArray?> =
        Result.success(
            jpeg.takeIf {
                cached.value[robotId]
                    ?.runs
                    .orEmpty()
                    .any { photoId in it.photoIds }
            },
        )

    override fun protect(photoIds: Set<String>) {
        opened = photoIds
    }

    override suspend fun removeAll(robotId: String): Result<Unit> {
        cached.value -= robotId
        removed += robotId
        return Result.success(Unit)
    }
}

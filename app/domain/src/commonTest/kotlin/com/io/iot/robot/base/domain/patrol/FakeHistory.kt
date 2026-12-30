package com.io.iot.robot.base.domain.patrol

import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow

/** 本体の履歴と、端末の写し。書いたものは、メモリーに置く。 */
class FakeHistory :
    HistoryApi,
    HistoryStore {
    /** 本体にあるもの。古い順に足す。 */
    val onRobot = mutableListOf<RunDetails>()
    val cached = mutableMapOf<String, RunDetails>()
    val orders = mutableMapOf<String, Long>()
    val photos = mutableMapOf<String, Int>()
    val removed = mutableListOf<String>()
    val calls = mutableListOf<String>()
    var pageSize = 2
    var photoSize = 100

    /** 呼ぶたびに、失敗させるかを決める。 */
    var failure: (String) -> RobotError? = { null }

    private inline fun <T> answer(
        call: String,
        value: () -> T,
    ): Result<T> {
        calls += call
        return failure(call)?.let { robotFailure(it) } ?: Result.success(value())
    }

    override suspend fun runs(
        robot: PairedRobot,
        before: String?,
    ): Result<RunPage> =
        answer("runs $before") {
            val newest = onRobot.map { it.run }.reversed()
            val from = newest.indexOfFirst { it.id == before } + 1
            val page = newest.drop(from).take(pageSize)
            RunPage(page, page.lastOrNull()?.id?.takeIf { from + pageSize < newest.size })
        }

    override suspend fun run(
        robot: PairedRobot,
        runId: String,
    ): Result<RunDetails> = answer("run $runId") { onRobot.first { it.run.id == runId } }

    override suspend fun photo(
        robot: PairedRobot,
        photoId: String,
    ): Result<ByteArray> = answer("photo $photoId") { ByteArray(photoSize) }

    override suspend fun deleteAll(robot: PairedRobot): Result<Unit> = answer("delete") { onRobot.clear() }

    override fun history(robotId: String): Flow<CachedHistory> = emptyFlow()

    override val photoBytes = MutableStateFlow(0L)

    override suspend fun startSync(robotId: String) =
        answer("start") {
            val finished = cached.values.filter { it.run.isFinished }.mapTo(mutableSetOf()) { it.run.id }
            SyncStart(finished, (orders.values.maxOrNull() ?: 0) + 1000)
        }

    override suspend fun savePage(
        robotId: String,
        firstOrder: Long,
        runIds: List<String>,
        changed: List<RunDetails>,
    ) = answer("save") {
        changed.forEach { cached[it.run.id] = it }
        runIds.forEachIndexed { index, id -> if (id in cached) orders[id] = firstOrder - index }
    }

    override suspend fun finishSync(
        robotId: String,
        runIds: Set<String>,
    ) = answer("finish") { cached.keys.retainAll(runIds) }.map { }

    override suspend fun missingPhotos(robotId: String) =
        answer("missing") {
            cached.values
                .flatMap { it.visits }
                .filter { it.photoId != null && it.photoId !in photos }
                .map { MissingPhoto(it.photoId!!, it.visitedAtMs) }
                .sortedByDescending { it.takenAtMs }
        }

    var otherBytes = 0L

    override suspend fun photoBytesSince(takenAtMs: Long) = Result.success(otherBytes + photos.values.sum())

    override suspend fun savePhoto(
        robotId: String,
        photo: MissingPhoto,
        jpeg: ByteArray,
    ) = answer("keep ${photo.photoId}") { photos[photo.photoId] = jpeg.size }

    override suspend fun photo(
        robotId: String,
        photoId: String,
    ): Result<ByteArray?> = Result.success(photos[photoId]?.let(::ByteArray))

    override fun protect(photoIds: Set<String>) = Unit

    override suspend fun removeAll(robotId: String) =
        answer("remove") {
            cached.clear()
            photos.clear()
            removed += robotId
        }.map { }
}

fun patrolRun(
    id: String,
    result: RunResult? = RunResult.COMPLETED,
    atMs: Long = 1000,
) = PatrolRun(
    id = id,
    startedAtMs = atMs,
    endedAtMs = if (result == null) null else atMs + 1000,
    durationMs = if (result == null) null else 1000,
    result = result,
    earlyReturn = false,
    clockSynced = true,
)

fun patrolVisit(
    seq: Int,
    photoId: String? = null,
    atMs: Long = 1000,
) = PatrolVisit(
    id = "visit-$seq",
    seq = seq,
    waypointName = "地点$seq",
    markerId = seq + 1,
    reached = true,
    reason = null,
    tempC = 24.0,
    humidPct = 45.0,
    abnormal = false,
    photoId = photoId,
    visitedAtMs = atMs,
)

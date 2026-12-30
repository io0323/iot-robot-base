package com.io.iot.robot.base.data.local

import com.io.iot.robot.base.data.remote.parse
import com.io.iot.robot.base.domain.patrol.CachedHistory
import com.io.iot.robot.base.domain.patrol.CachedRun
import com.io.iot.robot.base.domain.patrol.HistoryStore
import com.io.iot.robot.base.domain.patrol.MissReason
import com.io.iot.robot.base.domain.patrol.MissingPhoto
import com.io.iot.robot.base.domain.patrol.PatrolRun
import com.io.iot.robot.base.domain.patrol.PatrolVisit
import com.io.iot.robot.base.domain.patrol.PhotoLimit
import com.io.iot.robot.base.domain.patrol.RunDetails
import com.io.iot.robot.base.domain.patrol.RunResult
import com.io.iot.robot.base.domain.patrol.SyncStart
import com.io.iot.robot.base.domain.robot.RequestIds
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlin.concurrent.Volatile

class RoomHistoryStore(
    private val database: AppDatabase,
    private val files: PhotoFiles,
    /** 写真のファイルの名前。本体から届いた文字を、名前に使わない。 */
    private val names: RequestIds,
    private val nowMs: () -> Long,
    private val limitBytes: Long = PhotoLimit.TOTAL_BYTES,
) : HistoryStore {
    /** 壊れたファイルを開くと例外になるので、使うときに開く。 */
    private val dao get() = database.history()

    // 画面のスレッドで書き、写真を保存するスレッドで読む
    @Volatile
    private var open: Set<String> = emptySet()

    override fun history(robotId: String): Flow<CachedHistory> =
        flow {
            emitAll(
                combine(dao.runs(robotId), dao.visits(robotId), dao.photoIds(robotId)) { runs, visits, photoIds ->
                    val byRun = visits.groupBy { it.runId }
                    val stored = photoIds.toSet()
                    CachedHistory(
                        runs = runs.map { it.toCached(byRun[it.runId].orEmpty(), stored) },
                        syncedAtMs = runs.mapNotNull { it.syncedAtMs }.maxOrNull(),
                    )
                },
            )
            // 読めなくても、操縦と巡回は使えるようにする
        }.catch { emit(CachedHistory()) }

    override val photoBytes: Flow<Long> = flow { emitAll(dao.photoBytes()) }.catch { emit(0) }

    override suspend fun startSync(robotId: String): Result<SyncStart> =
        storing {
            // 登録の前に途切れた写真を消す
            val known = dao.oldestPhotos().mapTo(mutableSetOf()) { it.fileName }
            (files.names() - known).forEach { files.delete(it) }
            SyncStart(dao.finishedRunIds(robotId).toSet(), dao.lastPosition(robotId) + POSITION_GAP)
        }

    override suspend fun savePage(
        robotId: String,
        firstOrder: Long,
        runIds: List<String>,
        changed: List<RunDetails>,
    ): Result<Unit> =
        storing {
            val rows =
                changed.map { details ->
                    details.run.toRow(robotId) to details.visits.map { it.toRow(robotId, details.run.id) }
                }
            dao.savePage(robotId, firstOrder, runIds, rows)
        }

    override suspend fun finishSync(
        robotId: String,
        runIds: Set<String>,
    ): Result<Unit> = storing { deleteFiles(dao.finishSync(robotId, runIds, nowMs())) }

    override suspend fun missingPhotos(robotId: String): Result<List<MissingPhoto>> =
        storing { dao.missingPhotos(robotId).map { MissingPhoto(it.photoId, it.visitedAtMs) } }

    override suspend fun photoBytesSince(takenAtMs: Long): Result<Long> = storing { dao.photoBytesSince(takenAtMs) }

    override suspend fun savePhoto(
        robotId: String,
        photo: MissingPhoto,
        jpeg: ByteArray,
    ): Result<Unit> =
        storing {
            val name = "${names.next()}.jpg"
            files.write(name, jpeg)
            // ここで途切れたファイルは、次の startSync が消す
            dao.savePhoto(CachedPhotoRow(robotId, photo.photoId, name, jpeg.size.toLong(), photo.takenAtMs))
            removeOldest()
        }

    private suspend fun removeOldest() {
        val photos = dao.oldestPhotos()
        var total = photos.sumOf { it.bytes }
        for (photo in photos.filterNot { it.photoId in open }) {
            if (total <= limitBytes) {
                return
            }
            dao.removePhoto(photo.robotId, photo.photoId)
            files.delete(photo.fileName)
            total -= photo.bytes
        }
    }

    override suspend fun photo(
        robotId: String,
        photoId: String,
    ): Result<ByteArray?> =
        storing {
            dao.photo(robotId, photoId)?.let { row ->
                // ファイルだけがなければ、次の取り込みで読み直せるようにする
                files.read(row.fileName) ?: null.also { dao.removePhoto(robotId, photoId) }
            }
        }

    override fun protect(photoIds: Set<String>) {
        open = photoIds
    }

    override suspend fun removeAll(robotId: String): Result<Unit> = storing { deleteFiles(dao.removeAll(robotId)) }

    private suspend fun deleteFiles(photos: List<CachedPhotoRow>) = photos.forEach { files.delete(it.fileName) }

    private companion object {
        /** 1回の取り込みで置く件数より、十分に大きくする。 */
        const val POSITION_GAP = 1_000_000L
    }
}

private fun CachedRunRow.toCached(
    visits: List<CachedVisitRow>,
    stored: Set<String>,
) = CachedRun(
    details =
        RunDetails(
            PatrolRun(
                id = runId,
                startedAtMs = startedAtMs,
                endedAtMs = endedAtMs,
                durationMs = durationMs,
                result = result?.let { parse(it, RunResult.UNKNOWN) },
                earlyReturn = earlyReturn,
                clockSynced = clockSynced,
            ),
            visits.map { it.toDomain() },
        ),
    photoIds = visits.mapNotNullTo(mutableSetOf()) { visit -> visit.photoId?.takeIf { it in stored } },
)

private fun CachedVisitRow.toDomain() =
    PatrolVisit(
        id = visitId,
        seq = seq,
        waypointName = waypointName,
        markerId = markerId,
        reached = reached,
        reason = reason?.let { parse(it, MissReason.UNKNOWN) },
        tempC = tempC,
        humidPct = humidPct,
        abnormal = abnormal,
        photoId = photoId,
        visitedAtMs = visitedAtMs,
    )

private fun PatrolRun.toRow(robotId: String) =
    CachedRunRow(
        robotId = robotId,
        runId = id,
        position = 0,
        startedAtMs = startedAtMs,
        endedAtMs = endedAtMs,
        durationMs = durationMs,
        result = result?.name,
        earlyReturn = earlyReturn,
        clockSynced = clockSynced,
        syncedAtMs = null,
    )

private fun PatrolVisit.toRow(
    robotId: String,
    runId: String,
) = CachedVisitRow(
    robotId = robotId,
    runId = runId,
    seq = seq,
    visitId = id,
    waypointName = waypointName,
    markerId = markerId,
    reached = reached,
    reason = reason?.name,
    tempC = tempC,
    humidPct = humidPct,
    abnormal = abnormal,
    photoId = photoId,
    visitedAtMs = visitedAtMs,
)

package com.io.iot.robot.base.domain.patrol

import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotError
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 履歴と写真の取り込みと、一括削除。途中で切れても、次の取り込みで続きから読む。 */
class HistoryUseCase(
    private val api: HistoryApi,
    private val store: HistoryStore,
) {
    /** 2つを同時に動かすと、消したものを、もう片方が書き戻しうる。 */
    private val order = Mutex()

    /**
     * 本体にない巡回と写真は、一覧を最後まで読めたときだけ消す。
     *
     * onPhotos には、残りの写真の数を渡す。
     */
    suspend fun sync(
        robot: PairedRobot,
        onPhotos: (Int) -> Unit = {},
    ): Result<Unit> =
        order.withLock {
            val synced = syncRuns(robot)
            if (synced.isSuccess) syncPhotos(robot, onPhotos) else synced
        }

    /** 本体で消せたときだけ、端末の写しも消す。応答がなければ、どちらか分からないので残す。 */
    suspend fun deleteAll(robot: PairedRobot): Result<Unit> =
        order.withLock {
            val deleted = api.deleteAll(robot)
            if (deleted.isSuccess) store.removeAll(robot.robotId) else deleted
        }

    private suspend fun syncRuns(robot: PairedRobot): Result<Unit> {
        val start = store.startSync(robot.robotId).getOrElse { return Result.failure(it) }
        val found = linkedSetOf<String>()
        var before: String? = null
        do {
            val page = api.runs(robot, before).getOrElse { return Result.failure(it) }
            val firstOrder = start.firstOrder - found.size
            val loaded = load(robot, page.runs.filterNot { it.id in start.finishedRunIds })
            val ids = page.runs.map { it.id } - loaded.gone
            // 途中で読めなくなっても、そこまでの分は残す
            val saved = store.savePage(robot.robotId, firstOrder, ids, loaded.details)
            (loaded.failure ?: saved.exceptionOrNull())?.let { return Result.failure(it) }
            val sizeBefore = found.size
            found += ids
            before = page.next
            if (before != null && found.size == sizeBefore) {
                // 進まない一覧を、いつまでも読み続けない
                return robotFailure(RobotError.UNKNOWN)
            }
        } while (before != null)
        return store.finishSync(robot.robotId, found)
    }

    private class Loaded(
        val details: List<RunDetails>,
        /** 一覧を読んだ後に、本体から消えたもの。 */
        val gone: Set<String>,
        val failure: Throwable?,
    )

    private suspend fun load(
        robot: PairedRobot,
        runs: List<PatrolRun>,
    ): Loaded {
        val details = mutableListOf<RunDetails>()
        val gone = mutableSetOf<String>()
        for (run in runs) {
            val loaded = api.run(robot, run.id)
            when {
                loaded.isSuccess -> details += loaded.getOrThrow()
                loaded.robotError == RobotError.NOT_FOUND -> gone += run.id
                else -> return Loaded(details, gone, loaded.exceptionOrNull())
            }
        }
        return Loaded(details, gone, failure = null)
    }

    private suspend fun syncPhotos(
        robot: PairedRobot,
        onPhotos: (Int) -> Unit,
    ): Result<Unit> {
        val missing = store.missingPhotos(robot.robotId).getOrElse { return Result.failure(it) }
        missing.forEachIndexed { index, photo ->
            val newer = store.photoBytesSince(photo.takenAtMs).getOrElse { return Result.failure(it) }
            if (newer + PhotoLimit.ONE_BYTES > PhotoLimit.TOTAL_BYTES) {
                // 残りはさらに古い。読んでもすぐに消すことになり、取り込みのたびに読み直してしまう
                return Result.success(Unit)
            }
            onPhotos(missing.size - index)
            val jpeg = api.photo(robot, photo.photoId)
            val saved = jpeg.fold({ store.savePhoto(robot.robotId, photo, it) }, { Result.failure(it) })
            // 1枚だけの理由なら、ほかの写真は取り込む
            if (saved.isFailure && saved.robotError !in ONLY_THIS_PHOTO) {
                return saved
            }
        }
        return Result.success(Unit)
    }

    private companion object {
        val ONLY_THIS_PHOTO = setOf(RobotError.NOT_FOUND, RobotError.INVALID_REQUEST)
    }
}

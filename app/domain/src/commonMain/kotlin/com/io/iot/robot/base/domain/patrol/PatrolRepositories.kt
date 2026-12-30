package com.io.iot.robot.base.domain.patrol

import com.io.iot.robot.base.domain.robot.PairedRobot
import kotlinx.coroutines.flow.Flow

/** 本体の巡回の設定の読み書き（HTTP）。操縦権は要らない。 */
interface RouteApi {
    suspend fun load(robot: PairedRobot): Result<Route>

    /**
     * 新しい版を返す。
     *
     * ほかの端末が先に変えていたら REVISION_CONFLICT、巡回中なら INVALID_STATE で断られる。
     */
    suspend fun save(
        robot: PairedRobot,
        route: Route,
    ): Result<Int>
}

/** 本体の履歴と写真（HTTP）。 */
interface HistoryApi {
    /** 新しい順に1ページ。before は、前のページの next。 */
    suspend fun runs(
        robot: PairedRobot,
        before: String?,
    ): Result<RunPage>

    suspend fun run(
        robot: PairedRobot,
        runId: String,
    ): Result<RunDetails>

    /** 最後まで読めたときだけ成功。大きすぎるものは、読み切る前に INVALID_REQUEST で断る。 */
    suspend fun photo(
        robot: PairedRobot,
        photoId: String,
    ): Result<ByteArray>

    /** 履歴と写真をすべて消す。巡回中は INVALID_STATE で断られる。 */
    suspend fun deleteAll(robot: PairedRobot): Result<Unit>
}

/** 端末に取り込んだ巡回。 */
data class CachedRun(
    val details: RunDetails,
    /** 写真も取り込んである id。 */
    val photoIds: Set<String>,
)

data class CachedHistory(
    /** 新しい順。 */
    val runs: List<CachedRun> = emptyList(),
    /** 本体の一覧を、最後まで取り込んだ時刻。 */
    val syncedAtMs: Long? = null,
)

data class SyncStart(
    /** 終わりまで取り込んだ巡回の id。もう変わらないので、読み直さない。 */
    val finishedRunIds: Set<String>,
    /** 一覧の先頭の位置。大きいほど新しい。取り込み済みのものの、どれよりも大きい。 */
    val firstOrder: Long,
)

/** まだ取り込んでいない写真。 */
data class MissingPhoto(
    val photoId: String,
    val takenAtMs: Long,
)

/** 端末に残す、履歴と写真の写し。機体ごとに分ける。書けなければ STORAGE_FAILED。 */
interface HistoryStore {
    fun history(robotId: String): Flow<CachedHistory>

    /** すべての機体の写真の合計。 */
    val photoBytes: Flow<Long>

    /** 途中で切れた取り込みの残りを片づけて、始める。 */
    suspend fun startSync(robotId: String): Result<SyncStart>

    /**
     * 一覧の1ページ分。runIds の先頭から順に、firstOrder、firstOrder - 1、… の位置へ置く。
     *
     * changed は、新しいものと、前に取り込んだときは終わっていなかったもの。
     */
    suspend fun savePage(
        robotId: String,
        firstOrder: Long,
        runIds: List<String>,
        changed: List<RunDetails>,
    ): Result<Unit>

    /** 一覧を最後まで読めた。runIds にない巡回と写真を消す。 */
    suspend fun finishSync(
        robotId: String,
        runIds: Set<String>,
    ): Result<Unit>

    /** 新しい順。 */
    suspend fun missingPhotos(robotId: String): Result<List<MissingPhoto>>

    /** takenAtMs か、それより新しい写真の合計。どの機体のものも数える。 */
    suspend fun photoBytesSince(takenAtMs: Long): Result<Long>

    /** 途中までのものは残さない。合計が上限を超えたら、古い順に消す。 */
    suspend fun savePhoto(
        robotId: String,
        photo: MissingPhoto,
        jpeg: ByteArray,
    ): Result<Unit>

    /** 取り込んでいなければ null。 */
    suspend fun photo(
        robotId: String,
        photoId: String,
    ): Result<ByteArray?>

    /** 今開いている写真。容量のためには消さない。本体で消したものは、開いていても消す。 */
    fun protect(photoIds: Set<String>)

    /** 記録と写真をすべて消す。一括削除と、機体の登録を解除したとき。 */
    suspend fun removeAll(robotId: String): Result<Unit>
}

object PhotoLimit {
    /** 端末に残す写真の合計。 */
    const val TOTAL_BYTES: Long = 200_000_000

    /** 1枚の上限。本体の写真（1280 × 960）は 1 MB に届かない。 */
    const val ONE_BYTES: Int = 4_000_000
}

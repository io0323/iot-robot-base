package com.io.iot.robot.base.data.local

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.Insert
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "cached_runs", primaryKeys = ["robot_id", "run_id"])
internal data class CachedRunRow(
    @ColumnInfo(name = "robot_id") val robotId: String,
    @ColumnInfo(name = "run_id") val runId: String,
    /** 本体の一覧の順番。大きいほど新しい。時計の合っていない巡回があるので、日時では並べない。 */
    val position: Long,
    @ColumnInfo(name = "started_at") val startedAtMs: Long,
    @ColumnInfo(name = "ended_at") val endedAtMs: Long?,
    @ColumnInfo(name = "duration_ms") val durationMs: Long?,
    val result: String?,
    @ColumnInfo(name = "early_return") val earlyReturn: Boolean,
    @ColumnInfo(name = "clock_synced") val clockSynced: Boolean,
    /** 本体の一覧を最後まで読めた取り込みで、最後に見た時刻。 */
    @ColumnInfo(name = "synced_at") val syncedAtMs: Long?,
)

@Entity(tableName = "cached_visits", primaryKeys = ["robot_id", "run_id", "seq"])
internal data class CachedVisitRow(
    @ColumnInfo(name = "robot_id") val robotId: String,
    @ColumnInfo(name = "run_id") val runId: String,
    val seq: Int,
    @ColumnInfo(name = "visit_id") val visitId: String,
    @ColumnInfo(name = "waypoint_name") val waypointName: String,
    @ColumnInfo(name = "marker_id") val markerId: Int,
    val reached: Boolean,
    val reason: String?,
    @ColumnInfo(name = "temp_c") val tempC: Double?,
    @ColumnInfo(name = "humid_pct") val humidPct: Double?,
    val abnormal: Boolean,
    @ColumnInfo(name = "photo_id") val photoId: String?,
    @ColumnInfo(name = "visited_at") val visitedAtMs: Long,
)

/** 最後まで取り込めた写真。file_name は、写真のフォルダーの中の名前。 */
@Entity(tableName = "cached_photos", primaryKeys = ["robot_id", "photo_id"])
internal data class CachedPhotoRow(
    @ColumnInfo(name = "robot_id") val robotId: String,
    @ColumnInfo(name = "photo_id") val photoId: String,
    @ColumnInfo(name = "file_name") val fileName: String,
    val bytes: Long,
    @ColumnInfo(name = "taken_at") val takenAtMs: Long,
)

internal data class MissingPhotoRow(
    @ColumnInfo(name = "photo_id") val photoId: String,
    @ColumnInfo(name = "visited_at") val visitedAtMs: Long,
)

@Dao
internal interface HistoryDao {
    @Query("SELECT * FROM cached_runs WHERE robot_id = :robotId ORDER BY position DESC")
    fun runs(robotId: String): Flow<List<CachedRunRow>>

    @Query("SELECT * FROM cached_visits WHERE robot_id = :robotId ORDER BY seq")
    fun visits(robotId: String): Flow<List<CachedVisitRow>>

    @Query("SELECT photo_id FROM cached_photos WHERE robot_id = :robotId")
    fun photoIds(robotId: String): Flow<List<String>>

    @Query("SELECT coalesce(sum(bytes), 0) FROM cached_photos")
    fun photoBytes(): Flow<Long>

    @Query("SELECT run_id FROM cached_runs WHERE robot_id = :robotId AND result IS NOT NULL AND ended_at IS NOT NULL")
    suspend fun finishedRunIds(robotId: String): List<String>

    @Query("SELECT coalesce(max(position), 0) FROM cached_runs WHERE robot_id = :robotId")
    suspend fun lastPosition(robotId: String): Long

    @Upsert
    suspend fun saveRun(row: CachedRunRow)

    @Insert
    suspend fun addVisits(rows: List<CachedVisitRow>)

    @Query("DELETE FROM cached_visits WHERE robot_id = :robotId AND run_id = :runId")
    suspend fun removeVisits(
        robotId: String,
        runId: String,
    )

    @Query("UPDATE cached_runs SET position = :position WHERE robot_id = :robotId AND run_id = :runId")
    suspend fun place(
        robotId: String,
        runId: String,
        position: Long,
    )

    @Transaction
    suspend fun savePage(
        robotId: String,
        firstOrder: Long,
        runIds: List<String>,
        changed: List<Pair<CachedRunRow, List<CachedVisitRow>>>,
    ) {
        changed.forEach { (run, visits) ->
            saveRun(run)
            removeVisits(robotId, run.runId)
            addVisits(visits)
        }
        runIds.forEachIndexed { index, runId -> place(robotId, runId, firstOrder - index) }
    }

    @Query("SELECT run_id FROM cached_runs WHERE robot_id = :robotId")
    suspend fun runIds(robotId: String): List<String>

    @Query("DELETE FROM cached_runs WHERE robot_id = :robotId AND run_id = :runId")
    suspend fun removeRun(
        robotId: String,
        runId: String,
    )

    @Query("UPDATE cached_runs SET synced_at = :nowMs WHERE robot_id = :robotId")
    suspend fun markSynced(
        robotId: String,
        nowMs: Long,
    )

    @Query(
        "SELECT * FROM cached_photos WHERE robot_id = :robotId AND photo_id NOT IN" +
            " (SELECT photo_id FROM cached_visits WHERE robot_id = :robotId AND photo_id IS NOT NULL)",
    )
    suspend fun unusedPhotos(robotId: String): List<CachedPhotoRow>

    /** ファイルも消すものを返す。 */
    @Transaction
    suspend fun finishSync(
        robotId: String,
        runIds: Set<String>,
        nowMs: Long,
    ): List<CachedPhotoRow> {
        (runIds(robotId) - runIds).forEach {
            removeVisits(robotId, it)
            removeRun(robotId, it)
        }
        markSynced(robotId, nowMs)
        return unusedPhotos(robotId).onEach { removePhoto(robotId, it.photoId) }
    }

    @Query(
        "SELECT photo_id, visited_at FROM cached_visits WHERE robot_id = :robotId AND photo_id IS NOT NULL" +
            " AND photo_id NOT IN (SELECT photo_id FROM cached_photos WHERE robot_id = :robotId)" +
            " ORDER BY visited_at DESC",
    )
    suspend fun missingPhotos(robotId: String): List<MissingPhotoRow>

    @Query("SELECT coalesce(sum(bytes), 0) FROM cached_photos WHERE taken_at >= :takenAtMs")
    suspend fun photoBytesSince(takenAtMs: Long): Long

    @Query("SELECT * FROM cached_photos ORDER BY taken_at, photo_id")
    suspend fun oldestPhotos(): List<CachedPhotoRow>

    @Query("SELECT * FROM cached_photos WHERE robot_id = :robotId AND photo_id = :photoId")
    suspend fun photo(
        robotId: String,
        photoId: String,
    ): CachedPhotoRow?

    @Upsert
    suspend fun savePhoto(row: CachedPhotoRow)

    @Query("DELETE FROM cached_photos WHERE robot_id = :robotId AND photo_id = :photoId")
    suspend fun removePhoto(
        robotId: String,
        photoId: String,
    )

    @Query("SELECT * FROM cached_photos WHERE robot_id = :robotId")
    suspend fun photos(robotId: String): List<CachedPhotoRow>

    @Query("DELETE FROM cached_runs WHERE robot_id = :robotId")
    suspend fun removeRuns(robotId: String)

    @Query("DELETE FROM cached_visits WHERE robot_id = :robotId")
    suspend fun removeAllVisits(robotId: String)

    @Query("DELETE FROM cached_photos WHERE robot_id = :robotId")
    suspend fun removePhotos(robotId: String)

    /** ファイルも消すものを返す。 */
    @Transaction
    suspend fun removeAll(robotId: String): List<CachedPhotoRow> {
        val photos = photos(robotId)
        removeRuns(robotId)
        removeAllVisits(robotId)
        removePhotos(robotId)
        return photos
    }
}

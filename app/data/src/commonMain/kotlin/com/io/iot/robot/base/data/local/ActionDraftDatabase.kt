package com.io.iot.robot.base.data.local

import androidx.room3.ColumnInfo
import androidx.room3.ConstructedBy
import androidx.room3.Dao
import androidx.room3.Database
import androidx.room3.Entity
import androidx.room3.Query
import androidx.room3.RoomDatabase
import androidx.room3.RoomDatabaseConstructor
import androidx.room3.Upsert
import kotlinx.coroutines.flow.Flow

/** 編集中の定義。base は、編集を始めたときに本体にあった定義で、新しいものでは null。 */
@Entity(tableName = "action_drafts", primaryKeys = ["robot_id", "action_id"])
internal data class ActionDraftRow(
    @ColumnInfo(name = "robot_id") val robotId: String,
    @ColumnInfo(name = "action_id") val actionId: String,
    val definition: String,
    val base: String?,
    @ColumnInfo(name = "updated_at") val updatedAtMs: Long,
)

@Dao
internal interface ActionDraftDao {
    @Query("SELECT * FROM action_drafts WHERE robot_id = :robotId ORDER BY action_id")
    fun drafts(robotId: String): Flow<List<ActionDraftRow>>

    @Upsert
    suspend fun save(row: ActionDraftRow)

    @Query("DELETE FROM action_drafts WHERE robot_id = :robotId AND action_id = :actionId")
    suspend fun remove(
        robotId: String,
        actionId: String,
    )

    @Query("DELETE FROM action_drafts WHERE robot_id = :robotId")
    suspend fun removeAll(robotId: String)
}

/** 端末の中のデータベース。履歴の表は P4 で加える。 */
@Database(entities = [ActionDraftRow::class], version = 1)
@ConstructedBy(AppDatabaseConstructor::class)
abstract class AppDatabase : RoomDatabase() {
    internal abstract fun actionDrafts(): ActionDraftDao
}

// 実体は、Room が対象の OS ごとに作る
@Suppress("KotlinNoActualForExpect")
expect object AppDatabaseConstructor : RoomDatabaseConstructor<AppDatabase> {
    override fun initialize(): AppDatabase
}

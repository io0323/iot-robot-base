package com.io.iot.robot.base.data.local

import androidx.room3.AutoMigration
import androidx.room3.ConstructedBy
import androidx.room3.Database
import androidx.room3.RoomDatabase
import androidx.room3.RoomDatabaseConstructor

/** 端末の中のデータベース。版を上げても、編集中の下書きを失わないようにする。 */
@Database(
    entities = [ActionDraftRow::class, CachedRunRow::class, CachedVisitRow::class, CachedPhotoRow::class],
    version = 3,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3)],
)
@ConstructedBy(AppDatabaseConstructor::class)
abstract class AppDatabase : RoomDatabase() {
    internal abstract fun actionDrafts(): ActionDraftDao

    internal abstract fun history(): HistoryDao
}

// 実体は、Room が対象の OS ごとに作る
@Suppress("KotlinNoActualForExpect")
expect object AppDatabaseConstructor : RoomDatabaseConstructor<AppDatabase> {
    override fun initialize(): AppDatabase
}

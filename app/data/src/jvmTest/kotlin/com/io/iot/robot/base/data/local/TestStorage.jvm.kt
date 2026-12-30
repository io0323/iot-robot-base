package com.io.iot.robot.base.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import okio.FileSystem
import okio.Path

internal actual val files: FileSystem = FileSystem.SYSTEM

internal actual fun appPreferences(
    file: Path,
    onDamaged: () -> Unit,
): DataStore<Preferences> = openPreferences(file.toFile(), onDamaged)

// Android の SQLite は端末の外で動かないので、試験用に組み込んだものを使う
internal actual fun appDatabase(folder: Path): AppDatabase =
    Room.databaseBuilder<AppDatabase>("$folder/robot-base.db").setDriver(BundledSQLiteDriver()).build()

internal actual fun appPhotoFiles(folder: Path): PhotoFiles = FolderPhotoFiles(folder.toFile())

internal actual fun executeSql(
    folder: Path,
    statements: List<String>,
) = BundledSQLiteDriver().open("$folder/robot-base.db").use { file -> statements.forEach { file.execSQL(it) } }

internal actual fun moduleFolder(): String = "."

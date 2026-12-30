package com.io.iot.robot.base.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.sqlite.driver.NativeSQLiteDriver
import androidx.sqlite.execSQL
import okio.FileSystem
import okio.Path
import platform.Foundation.NSProcessInfo

internal actual val files: FileSystem = FileSystem.SYSTEM

internal actual fun appPreferences(
    file: Path,
    onDamaged: () -> Unit,
): DataStore<Preferences> = openPreferences(file.parent.toString(), file.name, onDamaged)

internal actual fun appDatabase(folder: Path): AppDatabase = openAppDatabase(folder.toString())

internal actual fun appPhotoFiles(folder: Path): PhotoFiles = ProtectedPhotoFiles(folder.toString())

internal actual fun executeSql(
    folder: Path,
    statements: List<String>,
) {
    val file = NativeSQLiteDriver().open("$folder/robot-base.db")
    try {
        statements.forEach { file.execSQL(it) }
    } finally {
        file.close()
    }
}

internal actual fun moduleFolder(): String = NSProcessInfo.processInfo.environment["ROBOT_BASE_MODULE_FOLDER"] as String

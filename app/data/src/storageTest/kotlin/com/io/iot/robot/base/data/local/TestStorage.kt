package com.io.iot.robot.base.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

internal expect val files: FileSystem

/** その OS のアプリが使う保存の部品。試験でも、本物を使う。 */
internal expect fun appPreferences(
    file: Path,
    onDamaged: () -> Unit = {},
): DataStore<Preferences>

internal expect fun appDatabase(folder: Path): AppDatabase

internal expect fun appPhotoFiles(folder: Path): PhotoFiles

/** 前の版のアプリが作ったデータベースの代わり。 */
internal expect fun executeSql(
    folder: Path,
    statements: List<String>,
)

/** リポジトリの app/data。前の版の表の形を読むため。 */
internal expect fun moduleFolder(): String

private var count = 0

internal fun createTestFolder(): Path =
    (FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "robot-base-test-${kotlin.random.Random.nextLong()}-${count++}")
        .also { files.createDirectories(it) }

internal fun Path.writeText(text: String) = files.write(this) { writeUtf8(text) }

internal fun Path.writeBytes(bytes: ByteArray) = files.write(this) { write(bytes) }

internal fun Path.readBytes(): ByteArray = files.read(this) { readByteArray() }

internal fun Path.names(): List<String> = files.list(this).map { it.name }

internal fun readSchema(version: Int): String =
    files.read(moduleFolder().toPath() / "schemas/com.io.iot.robot.base.data.local.AppDatabase/$version.json") {
        readUtf8()
    }

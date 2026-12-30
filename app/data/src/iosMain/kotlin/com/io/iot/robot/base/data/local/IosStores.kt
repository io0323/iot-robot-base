package com.io.iot.robot.base.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room3.Room
import androidx.sqlite.driver.NativeSQLiteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import okio.Path.Companion.toPath

/** 壊れたファイルは、空のものに置き換える。登録し直せば使えるので、起動を止めない。 */
fun openPreferences(
    folder: String,
    name: String,
    onDamaged: () -> Unit = {},
): DataStore<Preferences> =
    PreferenceDataStoreFactory.createWithPath(
        corruptionHandler =
            ReplaceFileCorruptionHandler {
                onDamaged()
                emptyPreferences()
            },
    ) {
        prepareFolder(folder)
        "$folder/$name".toPath()
    }

fun openAppDatabase(folder: String): AppDatabase {
    try {
        prepareFolder(folder)
    } catch (_: okio.IOException) {
        // 開くときにも失敗し、読み書きのたびに「保存できない」と伝わる。起動は止めない
    }
    return Room
        .databaseBuilder<AppDatabase>("$folder/robot-base.db")
        .setDriver(NativeSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
}

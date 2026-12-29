package com.io.iot.robot.base.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import java.io.File

/** 壊れたファイルは、空のものに置き換える。登録し直せば使えるので、起動を止めない。 */
fun openPreferences(
    file: File,
    onDamaged: () -> Unit = {},
): DataStore<Preferences> =
    PreferenceDataStoreFactory.create(
        corruptionHandler =
            ReplaceFileCorruptionHandler {
                onDamaged()
                emptyPreferences()
            },
    ) { file }

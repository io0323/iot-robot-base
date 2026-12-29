package com.io.iot.robot.base.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.core.IOException
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.retryWhen

private const val RETRY_MS = 5000L

/** 読めない間は空として扱い、間を空けて読み直す。例外で画面を落とさない。 */
internal fun DataStore<Preferences>.readable(): Flow<Preferences> =
    data.retryWhen { error, _ ->
        if (error is IOException) {
            emit(emptyPreferences())
            delay(RETRY_MS)
            true
        } else {
            false
        }
    }

/** 原因の例外は渡さない。文に中身が入りうる。 */
internal suspend fun DataStore<Preferences>.change(edit: (MutablePreferences) -> Unit): Result<Unit> =
    try {
        edit { edit(it) }
        Result.success(Unit)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        robotFailure(RobotError.STORAGE_FAILED)
    }

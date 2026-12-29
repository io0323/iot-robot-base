package com.io.iot.robot.base.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.io.iot.robot.base.domain.pairing.PairedRobotStore
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotConstants.Drive
import com.io.iot.robot.base.domain.settings.DriveSettingsStore
import com.io.iot.robot.base.domain.settings.SpeedLimit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@Serializable
private data class SavedRobot(
    val robotId: String,
    val name: String,
    val host: String,
    val port: Int,
)

/** 登録した機体と、速度の上限。トークンは入れない。 */
class RobotPreferences(
    private val store: DataStore<Preferences>,
) : PairedRobotStore,
    DriveSettingsStore {
    override val robots: Flow<List<PairedRobot>> = store.data.map { it.robots() }

    override suspend fun save(robot: PairedRobot) =
        change { saved -> saved.filterNot { it.robotId == robot.robotId } + robot }

    override suspend fun remove(robotId: String) = change { saved -> saved.filterNot { it.robotId == robotId } }

    override val maxLinearMps: Flow<Double> =
        store.data.map {
            (it[MAX_LINEAR_MPS] ?: SpeedLimit.DEFAULT_MPS).coerceIn(
                SpeedLimit.MIN_MPS,
                Drive.FORWARD_MAX_MPS,
            )
        }

    override suspend fun saveMaxLinearMps(value: Double) {
        store.edit { it[MAX_LINEAR_MPS] = value }
    }

    private suspend fun change(edit: (List<PairedRobot>) -> List<PairedRobot>) {
        store.edit { preferences ->
            val saved = edit(preferences.robots()).map { SavedRobot(it.robotId, it.name, it.host, it.port) }
            preferences[ROBOTS] = Json.encodeToString(saved)
        }
    }

    private fun Preferences.robots(): List<PairedRobot> =
        try {
            Json
                .decodeFromString<List<SavedRobot>>(this[ROBOTS] ?: "[]")
                .map { PairedRobot(it.robotId, it.name, it.host, it.port) }
        } catch (_: SerializationException) {
            // 読めない一覧で起動を止めない。登録し直せば直る
            emptyList()
        }

    private companion object {
        val ROBOTS = stringPreferencesKey("robots")
        val MAX_LINEAR_MPS = doublePreferencesKey("max_linear_mps")
    }
}

package com.io.iot.robot.base.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.io.iot.robot.base.domain.pairing.PairedRobotStore
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotConstants.Drive
import com.io.iot.robot.base.domain.settings.DriveSettingsStore
import com.io.iot.robot.base.domain.settings.SpeedLimit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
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
    /** 保存したファイルが壊れていて、空に置き換えた。登録し直したら false に戻す。 */
    private val fileDamaged: MutableStateFlow<Boolean> = MutableStateFlow(false),
) : PairedRobotStore,
    DriveSettingsStore {
    private val readable = store.readable()

    override val robots: Flow<List<PairedRobot>> = readable.map { it.robots().orEmpty() }

    override val damaged: Flow<Boolean> =
        combine(readable, fileDamaged) { preferences, damaged -> damaged || preferences.robots() == null }

    override suspend fun save(robot: PairedRobot) =
        change { saved -> saved.filterNot { it.robotId == robot.robotId } + robot }
            .onSuccess { fileDamaged.value = false }

    override suspend fun remove(robotId: String) = change { saved -> saved.filterNot { it.robotId == robotId } }

    override val maxLinearMps: Flow<Double> =
        readable.map {
            (it[MAX_LINEAR_MPS] ?: SpeedLimit.DEFAULT_MPS).coerceIn(
                SpeedLimit.MIN_MPS,
                Drive.FORWARD_MAX_MPS,
            )
        }

    override suspend fun saveMaxLinearMps(value: Double) = store.change { it[MAX_LINEAR_MPS] = value }

    private suspend fun change(edit: (List<PairedRobot>) -> List<PairedRobot>): Result<Unit> =
        store.change { preferences ->
            val saved = edit(preferences.robots().orEmpty()).map { SavedRobot(it.robotId, it.name, it.host, it.port) }
            preferences[ROBOTS] = Json.encodeToString(saved)
        }

    /** 読めない一覧は null。起動を止めず、登録し直せば直る。 */
    private fun Preferences.robots(): List<PairedRobot>? =
        try {
            Json
                .decodeFromString<List<SavedRobot>>(this[ROBOTS] ?: "[]")
                .map { PairedRobot(it.robotId, it.name, it.host, it.port) }
        } catch (_: SerializationException) {
            null
        }

    private companion object {
        val ROBOTS = stringPreferencesKey("robots")
        val MAX_LINEAR_MPS = doublePreferencesKey("max_linear_mps")
    }
}

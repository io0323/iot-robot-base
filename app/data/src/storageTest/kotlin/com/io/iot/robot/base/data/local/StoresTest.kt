package com.io.iot.robot.base.data.local

import androidx.datastore.preferences.core.stringPreferencesKey
import com.io.iot.robot.base.data.remote.encodeAction
import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionDraft
import com.io.iot.robot.base.domain.action.ActionPoint
import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotError
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 鍵の代わりに、1バイトずつずらすだけの偽物。 */
private class FakeCipher : TokenCipher {
    var lost = false

    override suspend fun encrypt(plain: ByteArray) = ByteArray(plain.size) { (plain[it] + 1).toByte() }

    override suspend fun decrypt(encrypted: ByteArray): ByteArray {
        check(!lost) { "key lost, value was ${encrypted.decodeToString()}" }
        return ByteArray(encrypted.size) { (encrypted[it] - 1).toByte() }
    }
}

class StoresTest {
    private val folder = createTestFolder()

    private fun store(name: String) = appPreferences(folder / "$name.preferences_pb")

    private val robot = PairedRobot("robot-1", "ロボット", "192.168.0.5", 8080)

    @AfterTest
    fun clean() {
        files.deleteRecursively(folder)
    }

    @Test
    fun keepsRobotsAndTheSpeedLimit() =
        runTest {
            val preferences = RobotPreferences(store("settings"))
            assertEquals(emptyList(), preferences.robots.first())
            assertEquals(0.3, preferences.maxLinearMps.first())
            preferences.save(robot)
            preferences.save(robot.copy(robotId = "robot-2"))
            preferences.save(robot.copy(host = "192.168.0.6"))
            assertEquals(listOf("robot-2", "robot-1"), preferences.robots.first().map { it.robotId })
            assertEquals(
                "192.168.0.6",
                preferences.robots
                    .first()
                    .last()
                    .host,
            )
            preferences.remove("robot-1")
            assertEquals(1, preferences.robots.first().size)
            preferences.saveMaxLinearMps(0.2)
            assertEquals(0.2, preferences.maxLinearMps.first())
            preferences.saveMaxLinearMps(9.0)
            assertEquals(0.5, preferences.maxLinearMps.first())
        }

    @Test
    fun tokensAreEncryptedOnDisk() =
        runTest {
            val cipher = FakeCipher()
            val tokens = EncryptedTokenStore(store("secrets"), cipher)
            assertEquals(RobotError.UNAUTHORIZED, tokens.load("robot-1").robotError)
            assertTrue(tokens.save("robot-1", AccessToken("s3cret")).isSuccess)
            assertEquals(AccessToken("s3cret"), tokens.load("robot-1").getOrThrow())
            assertFalse("s3cret" in (folder / "secrets.preferences_pb").readBytes().decodeToString())

            cipher.lost = true
            val unreadable = tokens.load("robot-1")
            assertEquals(RobotError.SECRET_UNREADABLE, unreadable.robotError)
            // 原因の文に値が入っていても、外へ渡さない
            assertEquals("SECRET_UNREADABLE", unreadable.exceptionOrNull()?.message)
            tokens.remove("robot-1")
            assertEquals(RobotError.UNAUTHORIZED, tokens.load("robot-1").robotError)
        }

    @Test
    fun startsEmptyWhenTheFilesAreBroken() =
        runTest {
            val broken = byteArrayOf(-1, -1, -1, -1, 7, 0, 9)
            val settings = (folder / "settings.preferences_pb").also { it.writeBytes(broken) }
            val secrets = (folder / "secrets.preferences_pb").also { it.writeBytes(broken) }
            val damaged = MutableStateFlow(false)
            val preferences = RobotPreferences(appPreferences(settings) { damaged.value = true }, damaged)
            val tokens = EncryptedTokenStore(appPreferences(secrets), FakeCipher())

            assertEquals(emptyList(), preferences.robots.first())
            assertEquals(0.3, preferences.maxLinearMps.first())
            assertTrue(preferences.damaged.first())
            assertEquals(RobotError.UNAUTHORIZED, tokens.load("robot-1").robotError)

            // 登録し直せば、続けて使える
            assertTrue(tokens.save("robot-1", AccessToken("t")).isSuccess)
            assertTrue(preferences.save(robot).isSuccess)
            assertEquals(listOf(robot), preferences.robots.first())
            assertFalse(preferences.damaged.first())
        }

    @Test
    fun startsEmptyWhenTheListIsBroken() =
        runTest {
            val file = store("settings")
            val preferences = RobotPreferences(file)
            file.updateData { it.toMutablePreferences().apply { set(stringPreferencesKey("robots"), "[{") } }
            assertEquals(emptyList(), preferences.robots.first())
            assertTrue(preferences.damaged.first())
            assertTrue(preferences.save(robot).isSuccess)
            assertFalse(preferences.damaged.first())
        }

    @Test
    fun failedWritesAreReturned() =
        runTest {
            // フォルダーの場所がファイルなので、書けない
            val blocker = (folder / "blocked").also { it.writeText("") }
            val file = appPreferences(blocker / "a.preferences_pb")
            val preferences = RobotPreferences(file)
            assertEquals(RobotError.STORAGE_FAILED, preferences.save(robot).robotError)
            assertEquals(RobotError.STORAGE_FAILED, preferences.saveMaxLinearMps(0.2).robotError)
            val tokens = EncryptedTokenStore(file, FakeCipher())
            val failed = tokens.save("robot-1", AccessToken("s3cret"))
            assertEquals(RobotError.STORAGE_FAILED, failed.robotError)
            assertFalse("s3cret" in failed.exceptionOrNull()!!.stackTraceToString())
            assertEquals(RobotError.STORAGE_FAILED, preferences.remove("robot-1").robotError)
        }

    @Test
    fun draftsSurviveARestart() =
        runTest {
            val base = ActionDefinition("wave", "手を振る", 1000, pan = listOf(ActionPoint.Head(0, 10.5)))
            // 検証に合格しない途中の形も残す
            val editing = base.copy(name = "", durationMs = 100, pan = base.pan!! + ActionPoint.Head(500, 90.0))
            val first = appDatabase(folder)
            with(RoomActionDraftStore(first) { 1 }) {
                assertTrue(save("robot-1", ActionDraft(base, base = null, baseRevision = null)).isSuccess)
                assertTrue(save("robot-1", ActionDraft(editing, base, 7)).isSuccess)
                assertTrue(save("robot-2", ActionDraft(base, base = null, baseRevision = null)).isSuccess)
            }
            first.close()

            val second = appDatabase(folder)
            with(RoomActionDraftStore(second) { 2 }) {
                assertEquals(listOf(ActionDraft(editing, base, 7)), drafts("robot-1").first())
                assertTrue(remove("robot-1", "wave").isSuccess)
                assertEquals(emptyList(), drafts("robot-1").first())
                assertEquals(1, drafts("robot-2").first().size)
                assertTrue(removeAll("robot-2").isSuccess)
                assertEquals(emptyList(), drafts("robot-2").first())
            }
            second.actionDrafts().save(ActionDraftRow("robot-1", "x", "{", null, null, 0))
            assertEquals(emptyList(), RoomActionDraftStore(second) { 3 }.drafts("robot-1").first())
            second.close()
        }

    /** 版 1 のアプリで残した下書きを、更新で失わない。 */
    @Test
    fun draftsSurviveTheUpgrade() =
        runTest {
            val base = ActionDefinition("wave", "手を振る", 1000)
            val schema = Json.parseToJsonElement(readSchema(1))
            val old = schema.jsonObject.getValue("database").jsonObject
            val table =
                old
                    .getValue("entities")
                    .jsonArray
                    .single()
                    .jsonObject
            val create = table.getValue("createSql").jsonPrimitive.content
            val setup = old.getValue("setupQueries").jsonArray.map { it.jsonPrimitive.content }
            val text = encodeAction(base)
            val row = "INSERT INTO action_drafts VALUES ('robot-1', 'wave', '$text', '$text', 5)"
            val tables = listOf(create.replace("\${TABLE_NAME}", "action_drafts"))
            executeSql(folder, tables + setup + "PRAGMA user_version = 1" + row)
            val database = appDatabase(folder)
            val drafts = RoomActionDraftStore(database) { 1 }.drafts("robot-1").first()
            assertEquals(listOf(ActionDraft(base, base, baseRevision = null)), drafts)
            database.close()
        }

    @Test
    fun aBrokenDatabaseDoesNotStopTheApp() =
        runTest {
            (folder / "robot-base.db").writeText("not a database".repeat(100))
            val database = appDatabase(folder)
            val drafts = RoomActionDraftStore(database) { 1 }
            assertEquals(emptyList(), drafts.drafts("robot-1").first())
            val draft = ActionDraft(ActionDefinition("wave", "手", 1000), base = null, baseRevision = null)
            assertEquals(RobotError.STORAGE_FAILED, drafts.save("robot-1", draft).robotError)
            database.close()
        }
}

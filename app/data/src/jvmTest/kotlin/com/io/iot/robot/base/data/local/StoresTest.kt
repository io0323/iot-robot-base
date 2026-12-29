package com.io.iot.robot.base.data.local

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotError
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.io.path.createTempDirectory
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
    private val folder = createTempDirectory().toFile()

    private fun store(name: String) = PreferenceDataStoreFactory.create { File(folder, "$name.preferences_pb") }

    private val robot = PairedRobot("robot-1", "ロボット", "192.168.0.5", 8080)

    @AfterTest
    fun clean() {
        folder.deleteRecursively()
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
            assertFalse("s3cret" in File(folder, "secrets.preferences_pb").readText(Charsets.ISO_8859_1))

            cipher.lost = true
            val unreadable = tokens.load("robot-1")
            assertEquals(RobotError.SECRET_UNREADABLE, unreadable.robotError)
            // 原因の文に値が入っていても、外へ渡さない
            assertEquals("SECRET_UNREADABLE", unreadable.exceptionOrNull()?.message)
            tokens.remove("robot-1")
            assertEquals(RobotError.UNAUTHORIZED, tokens.load("robot-1").robotError)
        }
}

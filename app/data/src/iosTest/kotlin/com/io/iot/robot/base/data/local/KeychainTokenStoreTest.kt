package com.io.iot.robot.base.data.local

import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotError
import kotlinx.coroutines.test.runTest
import okio.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** アプリを消しても残る Keychain の代わり。本物は、署名したアプリの中でだけ動くので、ios-e2e で確かめる。 */
private class FakeKeychain : Keychain {
    val values = mutableMapOf<String, String>()
    var broken = false

    private fun <T> use(block: () -> T): T {
        check(!broken) { "locked, values are $values" }
        return block()
    }

    override fun read(name: String) = use { values[name] }

    override fun write(
        name: String,
        value: String,
    ) = use { values[name] = value }

    override fun delete(name: String) = use { values -= name }

    override fun deleteAll() = use { values.clear() }
}

private class FakeMark(
    var there: Boolean? = false,
) : FirstLaunchMark {
    var broken = false

    override fun exists() = there

    override fun create() {
        if (broken) throw IOException("broken")
        there = true
    }
}

class KeychainTokenStoreTest {
    private val keychain = FakeKeychain()
    private val folder = createTestFolder()

    @AfterTest
    fun clean() = files.deleteRecursively(folder)

    @Test
    fun keepsTokensAcrossARestart() =
        runTest {
            val mark = FakeMark()
            val first = KeychainTokenStore(keychain, mark)
            assertEquals(RobotError.UNAUTHORIZED, first.load("robot-1").robotError)
            assertTrue(first.save("robot-1", AccessToken("s3cret")).isSuccess)
            val second = KeychainTokenStore(keychain, mark)
            assertEquals(AccessToken("s3cret"), second.load("robot-1").getOrThrow())
            assertTrue(second.remove("robot-1").isSuccess)
            assertEquals(RobotError.UNAUTHORIZED, second.load("robot-1").robotError)
        }

    /** P5a-08。 */
    @Test
    fun aReinstalledAppDoesNotUseTheOldToken() =
        runTest {
            keychain.values["robot-1"] = "old"
            // 消せない間は、使わない
            keychain.broken = true
            val mark = FakeMark()
            val tokens = KeychainTokenStore(keychain, mark)
            assertEquals(RobotError.SECRET_UNREADABLE, tokens.load("robot-1").robotError)
            assertEquals(false, mark.there)
            keychain.broken = false
            assertEquals(RobotError.UNAUTHORIZED, tokens.load("robot-1").robotError)
            assertTrue(keychain.values.isEmpty())
        }

    /** P5a-08。登録しないまま使っていても、残しておかない。 */
    @Test
    fun startingRemovesTheOldToken() =
        runTest {
            keychain.values["robot-1"] = "old"
            val mark = FakeMark()
            assertTrue(KeychainTokenStore(keychain, mark).removeLeftovers().isSuccess)
            assertTrue(keychain.values.isEmpty())
            keychain.values["robot-1"] = "current"
            assertTrue(KeychainTokenStore(keychain, mark).removeLeftovers().isSuccess)
            assertEquals("current", keychain.values["robot-1"])
        }

    @Test
    fun anUnreadableMarkDoesNotRemoveTheToken() =
        runTest {
            keychain.values["robot-1"] = "current"
            val mark = FakeMark(there = null)
            val tokens = KeychainTokenStore(keychain, mark)
            assertEquals(AccessToken("current"), tokens.load("robot-1").getOrThrow())
            mark.there = true
            assertEquals(AccessToken("current"), tokens.load("robot-1").getOrThrow())
        }

    /** 印がないまま保存すると、次の起動で消えてしまう。 */
    @Test
    fun doesNotSaveWithoutTheMark() =
        runTest {
            val tokens = KeychainTokenStore(keychain, FakeMark().apply { broken = true })
            assertEquals(RobotError.STORAGE_FAILED, tokens.save("robot-1", AccessToken("t")).robotError)
            assertTrue(keychain.values.isEmpty())
        }

    @Test
    fun failuresDoNotContainTheToken() =
        runTest {
            val tokens = KeychainTokenStore(keychain, FakeMark(there = true))
            tokens.save("robot-1", AccessToken("s3cret"))
            keychain.broken = true
            val failures =
                listOf(
                    tokens.load("robot-1") to RobotError.SECRET_UNREADABLE,
                    tokens.save("robot-1", AccessToken("s3cret")) to RobotError.STORAGE_FAILED,
                    tokens.remove("robot-1") to RobotError.STORAGE_FAILED,
                )
            for ((result, error) in failures) {
                assertEquals(error, result.robotError)
                assertFalse("s3cret" in result.exceptionOrNull()!!.stackTraceToString())
            }
        }

    @Test
    fun theMarkIsAFile() {
        val mark = FirstLaunchMarkFile("$folder/app")
        assertEquals(false, mark.exists())
        mark.create()
        assertEquals(true, mark.exists())
        // 途中がファイルなので、あるかどうかを確かめられない
        (folder / "blocked").writeText("")
        assertEquals(null, FirstLaunchMarkFile("$folder/blocked").exists())
    }
}

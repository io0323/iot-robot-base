package com.io.iot.robot.base.domain.pairing

import com.io.iot.robot.base.domain.action.ActionDraft
import com.io.iot.robot.base.domain.action.ActionDraftStore
import com.io.iot.robot.base.domain.patrol.FakeHistory
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotException
import com.io.iot.robot.base.domain.robot.UlidRequestIds
import com.io.iot.robot.base.domain.robot.robotError
import com.io.iot.robot.base.domain.robot.robotFailure
import com.io.iot.robot.base.domain.settings.SpeedLimit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val QR = "robot-base://pair?id=robot-1&host=192.168.0.5&port=8080&s=se%2Bcret%E3%81%82"

private class FakeApi : PairingApi {
    var info = RobotInfo("robot-1", "ロボット", "0.2.0", protocol = 1, pairingOpen = true)
    var unpaired: Result<Unit> = Result.success(Unit)
    val calls = mutableListOf<String>()

    override suspend fun info(
        host: String,
        port: Int,
    ): Result<RobotInfo> = Result.success(info).also { calls += "info $host:$port" }

    override suspend fun pair(
        host: String,
        port: Int,
        secret: String,
        deviceName: String,
    ): Result<AccessToken> = Result.success(AccessToken("token")).also { calls += "pair $secret $deviceName" }

    override suspend fun unpair(
        host: String,
        port: Int,
        token: AccessToken,
    ): Result<Unit> = unpaired.also { calls += "unpair" }
}

private class FakeStore :
    PairedRobotStore,
    TokenStore,
    ActionDraftStore {
    override val robots = MutableStateFlow(emptyList<PairedRobot>())
    val tokens = mutableMapOf<String, AccessToken>()
    override val damaged = MutableStateFlow(false)
    var saved: Result<Unit> = Result.success(Unit)
    var listed: Result<Unit> = Result.success(Unit)
    var removed: Result<Unit> = Result.success(Unit)
    val clearedDrafts = mutableListOf<String>()

    override suspend fun save(robot: PairedRobot) = listed.onSuccess { robots.value += robot }

    override suspend fun save(
        robotId: String,
        token: AccessToken,
    ) = saved.onSuccess { tokens[robotId] = token }

    override suspend fun load(robotId: String) =
        tokens[robotId]?.let { Result.success(it) } ?: robotFailure(RobotError.UNAUTHORIZED)

    override suspend fun remove(robotId: String): Result<Unit> {
        tokens -= robotId
        robots.value = robots.value.filterNot { it.robotId == robotId }
        return removed
    }

    override fun drafts(robotId: String) = emptyFlow<List<ActionDraft>>()

    override suspend fun save(
        robotId: String,
        draft: ActionDraft,
    ) = Result.success(Unit)

    override suspend fun remove(
        robotId: String,
        actionId: String,
    ) = Result.success(Unit)

    override suspend fun removeAll(robotId: String) = Result.success(Unit).also { clearedDrafts += robotId }
}

class PairingTest {
    private val api = FakeApi()
    private val store = FakeStore()
    private val pair = PairRobotUseCase(api, store, store, "端末")
    private val history = FakeHistory()
    private val unpair = UnpairRobotUseCase(api, store, store, store, history)
    private val robot = PairedRobot("robot-1", "ロボット", "192.168.0.5", 8080)

    @Test
    fun readsTheQrCode() {
        val code = assertNotNull(PairingCode.parse(" $QR\n"))
        assertEquals("se+cretあ", code.secret)
        assertEquals("robot-1", code.robotId)
        assertFalse("cret" in code.toString())
    }

    @Test
    fun refusesOtherQrCodes() {
        val broken =
            listOf(
                "",
                "https://example.com/?id=a&host=b&port=1&s=c",
                QR.replace("id=robot-1&", ""),
                QR.replace("s=se", "x=se"),
                QR.replace("8080", "0"),
                QR.replace("8080", "65536"),
                QR.replace("8080", "http"),
                QR.replace("192.168.0.5", "192.168.0.5%2F%40evil"),
                "$QR%2",
                QR.replace("%2B", "%zz"),
                "$QR&host=10.0.0.1",
            )
        broken.forEach { assertNull(PairingCode.parse(it), it) }
    }

    @Test
    fun savesTheRobotAndTheToken() =
        runTest {
            assertEquals(robot, pair(QR).getOrThrow())
            assertEquals(listOf("info 192.168.0.5:8080", "pair se+cretあ 端末"), api.calls)
            assertEquals(listOf(robot), store.robots.value)
            assertEquals(AccessToken("token"), store.tokens["robot-1"])
        }

    @Test
    fun neverSendsTheSecretToAnotherRobot() =
        runTest {
            api.info = api.info.copy(robotId = "robot-2")
            assertEquals(RobotError.ROBOT_MISMATCH, pair(QR).robotError)
            api.info = api.info.copy(robotId = "robot-1", protocol = 2)
            assertEquals(RobotError.PROTOCOL_MISMATCH, pair(QR).robotError)
            assertEquals(RobotError.INVALID_QR, pair("hello").robotError)
            assertTrue(api.calls.none { it.startsWith("pair") })
            assertTrue(store.robots.value.isEmpty())
        }

    @Test
    fun removesTheTokenFromTheRobotWhenItCannotBeSaved() =
        runTest {
            store.saved = robotFailure(RobotError.NOT_SUPPORTED)
            assertEquals(RobotError.NOT_SUPPORTED, pair(QR).robotError)
            assertEquals("unpair", api.calls.last())
            assertTrue(store.robots.value.isEmpty())
        }

    @Test
    fun removesTheRegistrationWhenTheListCannotBeSaved() =
        runTest {
            store.listed = robotFailure(RobotError.STORAGE_FAILED)
            assertEquals(RobotError.STORAGE_FAILED, pair(QR).robotError)
            assertEquals("unpair", api.calls.last())
            assertTrue(store.tokens.isEmpty())
        }

    @Test
    fun reportsWhatCouldNotBeRemoved() =
        runTest {
            pair(QR)
            store.removed = robotFailure(RobotError.STORAGE_FAILED)
            assertEquals(RobotError.STORAGE_FAILED, unpair(robot).robotError)
            // 失敗しても、残りは消す
            assertEquals(listOf("robot-1"), store.clearedDrafts)
        }

    @Test
    fun unpairingRemovesBoth() =
        runTest {
            for (answer in listOf(Result.success(Unit), robotFailure(RobotError.UNAUTHORIZED))) {
                pair(QR)
                api.unpaired = answer
                assertTrue(unpair(robot).isSuccess)
                assertTrue(store.robots.value.isEmpty() && store.tokens.isEmpty())
            }
        }

    @Test
    fun unpairingKeepsEverythingWhenTheRobotIsNotReached() =
        runTest {
            pair(QR)
            api.unpaired = robotFailure(RobotError.NOT_CONNECTED)
            assertEquals(RobotError.NOT_CONNECTED, unpair(robot).robotError)
            assertEquals(1, store.tokens.size)
            assertEquals(emptyList(), history.removed)
            unpair.forget(robot)
            assertTrue(store.robots.value.isEmpty() && store.tokens.isEmpty())
            assertEquals(listOf("robot-1"), history.removed)
        }

    @Test
    fun tokensAndFailuresDoNotShowTheirContents() {
        assertFalse("abc" in AccessToken("abc").toString())
        assertEquals("NOT_FOUND", RobotException(RobotError.NOT_FOUND).message)
        assertEquals(RobotError.UNKNOWN, Result.failure<Unit>(IllegalStateException("abc")).robotError)
    }

    @Test
    fun acceptsOnlyHomeAddresses() {
        val home = listOf("10.0.0.1", "10.255.1.1", "172.16.0.1", "172.31.9.9", "192.168.1.2", "169.254.3.4")
        val development = listOf("127.0.0.1", "10.0.2.2")
        val outside =
            listOf(
                "8.8.8.8",
                "172.15.0.1",
                "172.32.0.1",
                "192.169.0.1",
                "169.253.0.1",
                "0.0.0.0",
                "224.0.0.1",
                "010.0.0.1",
                "10.0.0",
                "10.0.0.256",
                "10.0.0.1.2",
                "10.0.0.-1",
                "0x0a.0.0.1",
                "localhost",
                "::1",
                "",
            )
        for (allowDevelopment in listOf(true, false)) {
            val policy = HomeAddress(allowDevelopment)
            home.forEach { assertTrue(policy.isAllowed(it), it) }
            outside.forEach { assertFalse(policy.isAllowed(it), it) }
            development.forEach { assertEquals(allowDevelopment, policy.isAllowed(it), it) }
        }
    }

    @Test
    fun requestIdsAreUlids() {
        val ids = UlidRequestIds(nowMs = { 1_469_918_176_385 }, random = Random(1))
        val first = ids.next()
        assertEquals("01ARYZ6S41", first.take(10))
        assertEquals(26, first.length)
        assertTrue(first != ids.next())
        assertEquals(26, UlidRequestIds().next().length)
    }

    @Test
    fun theSettingOnlyLowersTheSpeed() {
        assertEquals(0.2, SpeedLimit.effectiveMps(settingMps = 0.2, robotMaxMps = 0.3))
        assertEquals(0.3, SpeedLimit.effectiveMps(settingMps = 0.5, robotMaxMps = 0.3))
    }
}

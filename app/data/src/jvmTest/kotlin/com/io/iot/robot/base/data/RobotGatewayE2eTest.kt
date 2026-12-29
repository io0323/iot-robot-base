package com.io.iot.robot.base.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.io.iot.robot.base.data.local.EncryptedTokenStore
import com.io.iot.robot.base.data.local.RobotPreferences
import com.io.iot.robot.base.data.local.TokenCipher
import com.io.iot.robot.base.data.remote.Endpoints
import com.io.iot.robot.base.data.remote.KtorControlSocketFactory
import com.io.iot.robot.base.data.remote.PairingHttpApi
import com.io.iot.robot.base.data.remote.SystemHostResolver
import com.io.iot.robot.base.data.remote.WebSocketRobotGateway
import com.io.iot.robot.base.data.remote.createRobotHttpClient
import com.io.iot.robot.base.domain.drive.DriveSessionUseCase
import com.io.iot.robot.base.domain.drive.HeadSessionUseCase
import com.io.iot.robot.base.domain.drive.StickInput
import com.io.iot.robot.base.domain.pairing.HomeAddress
import com.io.iot.robot.base.domain.pairing.PairRobotUseCase
import com.io.iot.robot.base.domain.pairing.UnpairRobotUseCase
import com.io.iot.robot.base.domain.robot.ConnectionError
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.ControlledRequestUseCase
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.RobotStatus
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.domain.robot.UlidRequestIds
import com.io.iot.robot.base.domain.robot.robotError
import com.io.iot.robot.base.domain.safety.EmergencyStopState
import com.io.iot.robot.base.domain.safety.EmergencyStopUseCase
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.URLEncoder
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/** Keystore の代わり。JVM には OS の鍵がない。 */
private object PlainCipher : TokenCipher {
    override suspend fun encrypt(plain: ByteArray) = plain

    override suspend fun decrypt(encrypted: ByteArray) = encrypted
}

/** 1台の端末。アプリと同じ部品を組み立てる。 */
private class Device(
    parent: CoroutineScope,
    private val name: String,
) {
    private val job = Job(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + job)
    private val folder = createTempDirectory().toFile()
    private val client = createRobotHttpClient()
    private val endpoints = Endpoints(SystemHostResolver(), HomeAddress(allowDevelopment = true))
    private val api = PairingHttpApi(client, endpoints)
    private val start = TimeSource.Monotonic.markNow()
    private val ids = UlidRequestIds()
    private val robots = RobotPreferences(store("settings"))
    private val tokens = EncryptedTokenStore(store("secrets"), PlainCipher)
    val gateway =
        WebSocketRobotGateway(KtorControlSocketFactory(client), endpoints, tokens, scope) {
            start.elapsedNow().inWholeMilliseconds
        }
    val control = ControlledRequestUseCase(gateway, ids)
    val stop = EmergencyStopUseCase(gateway, ids, scope)
    val stick = MutableStateFlow(StickInput.CENTER)
    val headStick = MutableStateFlow(StickInput.CENTER)
    private var driving: Job? = null

    private fun store(name: String) = PreferenceDataStoreFactory.create { File(folder, "$name.preferences_pb") }

    suspend fun pair(qr: String): Result<PairedRobot> = PairRobotUseCase(api, robots, tokens, name)(qr)

    suspend fun unpair(robot: PairedRobot) = UnpairRobotUseCase(api, robots, tokens)(robot)

    suspend fun connect(robot: PairedRobot) {
        gateway.connect(robot)
        awaitStatus { true }
    }

    /** 「操縦を始める」。成功してから、走行の指令を送り始める。 */
    suspend fun startDriving() {
        // 人が次のボタンを押すまでの間。behavior は安全状態を最長50 ms遅れて知り、それまでは断る
        delay(200)
        assertTrue(control.startManual().isSuccess, "mode.start: ${gateway.status.value}")
        driving =
            scope.launch {
                launch { HeadSessionUseCase(gateway)(headStick) }
                DriveSessionUseCase(gateway)(stick, maxLinearMps = 0.3)
            }
        awaitStatus { it.mode == Mode.MANUAL }
    }

    suspend fun stopDriving() {
        driving?.cancelAndJoin()
    }

    suspend fun awaitStatus(accept: (RobotStatus) -> Boolean): RobotStatus =
        withTimeout(15_000) {
            gateway.connection.first { it is ConnectionState.Connected }
            gateway.status.first { it != null && accept(it) }!!
        }

    /** 「確認しました」。画面に出ている理由だけを送る。原因が残っていれば、押し直す。 */
    suspend fun acknowledge() {
        withTimeout(8_000) {
            while (gateway.status.value?.safety != SafetyState.OK) {
                val shown =
                    gateway.status.value
                        ?.reasons
                        .orEmpty()
                val answer = control.acknowledge(shown)
                assertTrue(answer.robotError in setOf(null, RobotError.REASON_REMAINS), "ack: ${answer.robotError}")
                delay(250)
            }
        }
    }

    suspend fun close() {
        stopDriving()
        gateway.disconnect()
        job.cancel()
        client.close()
        folder.deleteRecursively()
    }
}

/** シミュレーターを相手に、登録から操縦の再開までを通す。make app-e2e から動かす。 */
class RobotGatewayE2eTest {
    private val room = createRobotHttpClient()
    private val secret = File(checkNotNull(System.getenv("ROBOT_BASE_PAIRING_SECRET_FILE"))).readText().trim()

    private suspend fun state(): JsonObject =
        Json.parseToJsonElement(room.get("http://127.0.0.1:8090/state").bodyAsText()).jsonObject

    private suspend fun value(name: String) = state().getValue(name).jsonPrimitive.double

    private suspend fun fault(command: String) {
        val response =
            room.post("http://127.0.0.1:8090/faults") {
                setBody(TextContent("""{"command":"$command"}""", ContentType.Application.Json))
            }
        assertEquals(200, response.status.value, command)
    }

    /** 指令なしで、動かないことを確かめる。 */
    private suspend fun staysStill(ms: Long) {
        val before = value("travel_m")
        delay(ms)
        assertTrue(abs(value("travel_m") - before) < 0.002, "moved without the operator")
    }

    private suspend fun drivesForward(device: Device) {
        val before = value("travel_m")
        device.stick.value = StickInput(x = 0.0, y = 1.0)
        delay(1000)
        assertTrue(value("travel_m") - before > 0.1, "did not move")
    }

    private suspend fun waitForRobot() =
        withTimeout(30_000) {
            while (runCatching { room.get("http://127.0.0.1:8080/v1/info").status.value }.getOrNull() != 200) delay(200)
        }

    @Test
    fun operatesTheRobot() =
        runBlocking {
            waitForRobot()
            val id = Json.parseToJsonElement(room.get("http://127.0.0.1:8080/v1/info").bodyAsText())
            val robotId =
                id.jsonObject
                    .getValue("robot_id")
                    .jsonPrimitive.content
            val qr = "robot-base://pair?id=$robotId&host=localhost&port=8080&s=${URLEncoder.encode(secret, "UTF-8")}"
            val first = Device(this, "1台目")
            val second = Device(this, "2台目")
            try {
                step("登録") {
                    assertEquals(RobotError.PAIRING_FAILED, first.pair(qr + "x").robotError)
                    assertEquals(RobotError.ROBOT_MISMATCH, first.pair(qr.replace(robotId, "other")).robotError)
                }
                val robot = first.pair(qr).getOrThrow()
                assertEquals(robot, second.pair(qr).getOrThrow())
                first.connect(robot)
                second.connect(robot)
                step("つないだだけでは操縦権を取らない") {
                    first.awaitStatus { it.mode == Mode.IDLE && it.safety == SafetyState.SAFE_STOP }
                    assertEquals(
                        Controller.NONE,
                        first.gateway.status.value
                            ?.controller,
                    )
                    assertEquals(RobotError.SAFETY_NOT_OK, first.control.startManual().robotError)
                    staysStill(500)
                }
                step("確認して操縦する") {
                    first.acknowledge()
                    first.startDriving()
                    drivesForward(first)
                    first.headStick.value = StickInput(x = -1.0, y = 0.0)
                    delay(500)
                    first.headStick.value = StickInput.CENTER
                    first.awaitStatus { it.headPanDeg!! > 10 }
                    first.stick.value = StickInput.CENTER
                    delay(700)
                    staysStill(300)
                }
                step("ほかの端末は操縦できない") {
                    assertEquals(RobotError.CONTROL_BUSY, second.control.startManual().robotError)
                }
                step("異常な切断、つなぎ直し、確認、再開を10秒以内に行う") { reconnectsAndResumes(first) }
                step("緊急停止、解除、確認、再開") {
                    drivesForward(first)
                    // 操縦していない端末からも止められる
                    second.stop()
                    withTimeout(1000) { second.stop.state.first { it == EmergencyStopState.READY } }
                    first.awaitStatus { it.safety == SafetyState.E_STOP && it.mode == Mode.IDLE }
                    first.stopDriving()
                    first.stick.value = StickInput.CENTER
                    delay(500)
                    staysStill(1000)
                    assertEquals(RobotError.SAFETY_NOT_OK, first.control.startManual().robotError)
                    assertTrue(first.control.release().isSuccess)
                    first.awaitStatus { it.safety != SafetyState.E_STOP }
                    first.acknowledge()
                    first.startDriving()
                    drivesForward(first)
                }
                step("正常な切断では、通信断にならない") {
                    first.stopDriving()
                    first.gateway.disconnect()
                    val status = second.awaitStatus { it.mode == Mode.IDLE }
                    delay(1000)
                    assertEquals(
                        emptySet(),
                        second.gateway.status.value
                            ?.reasons,
                        "$status",
                    )
                }
                step("登録を解除すると、つなぎ直さない") {
                    second.unpair(robot).getOrThrow()
                    val failed = withTimeout(5000) { second.gateway.connection.first { it is ConnectionState.Failed } }
                    assertEquals(ConnectionError.UNAUTHORIZED, assertIs<ConnectionState.Failed>(failed).cause)
                }
            } finally {
                first.close()
                second.close()
                room.close()
            }
        }

    private suspend fun reconnectsAndResumes(device: Device) {
        val start = TimeSource.Monotonic.markNow()
        drivesForward(device)
        fault("net.drop")
        device.gateway.connection.first { it is ConnectionState.Reconnecting }
        device.stopDriving()
        // スティックは倒したまま。つながっても、人が始めるまで動かない
        val status = device.awaitStatus { it.safety == SafetyState.SAFE_STOP && StopReason.COMM_LOST in it.reasons }
        assertEquals(Controller.NONE, status.controller, "同じ端末は、待たずに取り直せる")
        delay(500)
        staysStill(1000)
        device.stick.value = StickInput.CENTER
        device.acknowledge()
        device.startDriving()
        drivesForward(device)
        device.stick.value = StickInput.CENTER
        val elapsed = start.elapsedNow().inWholeMilliseconds
        println("  異常な切断から再開まで $elapsed ms")
        assertTrue(elapsed < 10_000, "took $elapsed ms")
        delay(700)
    }

    private suspend fun step(
        name: String,
        block: suspend () -> Unit,
    ) {
        try {
            block()
        } catch (error: Throwable) {
            throw AssertionError("$name: ${error.message}", error)
        }
        println("PASS $name")
    }
}

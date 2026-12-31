package com.io.iot.robot.base.data

import com.io.iot.robot.base.data.remote.createRobotHttpClient
import com.io.iot.robot.base.domain.action.ActionEnding
import com.io.iot.robot.base.domain.action.ActionPoint
import com.io.iot.robot.base.domain.action.BUILTIN_ACTION_IDS
import com.io.iot.robot.base.domain.action.duplicate
import com.io.iot.robot.base.domain.action.endingOf
import com.io.iot.robot.base.domain.action.problems
import com.io.iot.robot.base.domain.drive.StickInput
import com.io.iot.robot.base.domain.robot.ConnectionError
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.domain.robot.robotError
import com.io.iot.robot.base.domain.safety.EmergencyStopState
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.TimeSource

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
                    // 首の角度は、初めての指令で中央に落ち着くまで分からない。走りながら待つと、後の手順で壁に着く
                    first.headStick.value = StickInput(x = 0.0, y = 1.0)
                    first.awaitStatus { it.headPanDeg != null }
                    first.headStick.value = StickInput.CENTER
                    drivesForward(first)
                    first.headStick.value = StickInput(x = -1.0, y = 0.0)
                    delay(500)
                    first.headStick.value = StickInput.CENTER
                    first.awaitStatus { (it.headPanDeg ?: 0.0) > 10 }
                    first.stick.value = StickInput.CENTER
                    delay(700)
                    staysStill(300)
                }
                step("ほかの端末は操縦できない") {
                    assertEquals(RobotError.CONTROL_BUSY, second.control.startManual().robotError)
                }
                step("映像を見ながら操縦し、カメラが止まっても続ける") { drivesWithTheVideo(first, second) }
                step("異常な切断、つなぎ直し、確認、再開を10秒以内に行う") { reconnectsAndResumes(first) }
                step("つなぎ直した後は、映像も戻る") {
                    first.awaitFrames(5)
                    first.stopWatching()
                }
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
                step("自作のアクションを作り、再生し、消す") { playsAnAction(first, second, robot) }
                patrols(first, second, robot)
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
                    second.awaitFrames(1)
                    second.unpair(robot).getOrThrow()
                    val failed = withTimeout(5000) { second.gateway.connection.first { it is ConnectionState.Failed } }
                    assertEquals(ConnectionError.UNAUTHORIZED, assertIs<ConnectionState.Failed>(failed).cause)
                    val last = second.frames.size
                    delay(1000)
                    assertEquals(last, second.frames.size, "解除した後も映像が届いている")
                }
            } finally {
                first.close()
                second.close()
                room.close()
            }
        }

    /** P4b-03、05〜09。巡回の部屋へ移し、ルートの保存から一括削除までを通す。 */
    private suspend fun patrols(
        first: Device,
        second: Device,
        robot: PairedRobot,
    ) {
        first.stick.value = StickInput.CENTER
        first.stopDriving()
        first.control.finish(stopMode = true)
        first.awaitStatus { it.mode == Mode.IDLE && it.controller == Controller.NONE }
        val patrol = PatrolE2e(first, second, robot, ::enterPatrolRoom, ::fault, ::staysStill)
        step("後から保存したルートは断られ、編集が残る") { patrol.routeConflict() }
        step("離れても切れても巡回は続き、つなぎ直して中止できる") { patrol.survivesLeaving() }
        step("巡回中に、ほかの端末から緊急停止できる") { patrol.emergencyStop() }
        step("巡回を終え、履歴と写真を取り込む") { patrol.completes() }
        step("写真の取り込みを途中で切っても、壊れた写真が残らない") { patrol.interruptedPhotos() }
        step("本体で消した履歴が、ほかの端末からも消える") { patrol.deletesEverywhere() }
    }

    /** 巡回の部屋の出発点に置き直す。 */
    private suspend fun enterPatrolRoom() =
        withTimeout(20_000) {
            val body = TextContent("""{"name":"patrol"}""", ContentType.Application.Json)
            // 止まりきるまでは断られる
            while (room.post("http://127.0.0.1:8090/scenario") { setBody(body) }.status.value != 200) delay(100)
            while (!state().getValue("camera_ready").jsonPrimitive.boolean) delay(100)
        }

    /** E-03。アプリの部品だけで、保存から削除までを通す。 */
    private suspend fun playsAnAction(
        device: Device,
        other: Device,
        robot: PairedRobot,
    ) {
        device.stick.value = StickInput.CENTER
        device.stopDriving()
        device.control.finish(stopMode = true)
        device.awaitStatus { it.mode == Mode.IDLE && it.controller == Controller.NONE }
        delay(700)

        val saved =
            device.actions
                .list(robot)
                .getOrThrow()
                .actions
        assertEquals(BUILTIN_ACTION_IDS, saved.filter { it.builtin }.mapTo(mutableSetOf()) { it.definition.id })
        val nod = saved.first { it.definition.id == "nod" }.definition
        val pan = listOf(ActionPoint.Head(0, 0.0), ActionPoint.Head(500, 30.0), ActionPoint.Head(3000, 30.0))
        val own = nod.duplicate("e2e-wave", "のコピー").copy(durationMs = 3000, tilt = null, pan = pan)
        assertEquals(emptyList(), own.problems())
        device.actions.save(robot, own, revision = null).getOrThrow()
        val stored = other.actions.list(robot).getOrThrow()
        val first = stored.actions.single { !it.builtin }
        assertEquals(own, first.definition)
        // 2台で変えたら、後の保存を断る。先の変更は残る
        val byOther = own.copy(name = "ほかの端末")
        other.actions.save(robot, byOther, first.revision).getOrThrow()
        val late = device.actions.save(robot, own.copy(name = "後から"), first.revision)
        assertEquals(RobotError.REVISION_CONFLICT, late.robotError)
        val latest = device.actions.list(robot).getOrThrow()
        val second = latest.actions.single { !it.builtin }
        assertEquals(byOther, second.definition)
        device.actions.save(robot, own, second.revision).getOrThrow()
        val tooFast = own.copy(id = "e2e-bad", pan = listOf(ActionPoint.Head(0, 0.0), ActionPoint.Head(50, 60.0)))
        assertEquals(RobotError.ACTION_INVALID, device.actions.save(robot, tooFast, revision = null).robotError)

        // 最後まで再生する。終わっても、操縦権は持ったまま
        assertEquals(ActionEnding.COMPLETED, ending(device, own.id) { awaitStatus { (it.headPanDeg ?: 0.0) > 25 } })
        assertEquals(
            Controller.SELF,
            device.gateway.status.value
                ?.controller,
        )
        // 「止める」
        assertEquals(ActionEnding.CANCELLED, ending(device, own.id) { control.stopMode().getOrThrow() })
        // 背面に回ると止まり、操縦権が空いて、ほかの端末がすぐに使える
        assertEquals(ActionEnding.CANCELLED, ending(device, own.id) { control.finish(stopMode = true) })
        device.awaitStatus { it.controller == Controller.NONE }
        assertEquals(ActionEnding.CANCELLED, ending(other, own.id) { control.finish(stopMode = true) })
        // 緊急停止でも終わる。解除と確認をするまで、もう一度は始められない
        assertEquals(ActionEnding.SAFETY_STOP, ending(device, own.id) { stop() })
        assertEquals(RobotError.SAFETY_NOT_OK, device.control.startAction(own.id).robotError)
        device.control.release().getOrThrow()
        device.awaitStatus { it.safety != SafetyState.E_STOP }
        device.acknowledge()
        device.control.finish(stopMode = false)

        device.actions.delete(robot, own.id).getOrThrow()
        val rest = device.actions.list(robot).getOrThrow()
        assertTrue(rest.actions.none { it.definition.id == own.id })
        delay(200)
        assertEquals(RobotError.NOT_FOUND, device.control.startAction(own.id).robotError)
        assertEquals(RobotError.BUILTIN_READONLY, device.actions.delete(robot, "nod").robotError)
        device.startDriving()
    }

    /** 再生を始め、block を行ってから、終わり方を受け取るまで待つ。 */
    private suspend fun ending(
        device: Device,
        actionId: String,
        block: suspend Device.() -> Unit,
    ): ActionEnding =
        coroutineScope {
            val ended =
                async {
                    device.gateway.events
                        .mapNotNull { it.endingOf(actionId) }
                        .first()
                }
            yield()
            assertEquals(null, device.control.startAction(actionId).robotError)
            device.awaitStatus { it.mode == Mode.ACTION }
            device.block()
            withTimeout(10_000) { ended.await() }.also { device.awaitStatus { it.mode == Mode.IDLE } }
        }

    private suspend fun drivesWithTheVideo(
        device: Device,
        other: Device,
    ) {
        device.watch()
        other.watch()
        device.awaitFrames(20)
        other.awaitFrames(5)
        assertTrue(device.frames.all { it.jpeg.size > 1000 })
        assertTrue(device.frames.zipWithNext().all { (before, after) -> before.sequence < after.sequence })
        fault("camera.freeze")
        delay(500)
        val last = device.frames.size
        drivesForward(device)
        assertEquals(last, device.frames.size)
        assertEquals(
            Mode.MANUAL,
            device.gateway.status.value
                ?.mode,
        )
        device.stick.value = StickInput.CENTER
        fault("camera.thaw")
        device.awaitFrames(5)
        delay(700)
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

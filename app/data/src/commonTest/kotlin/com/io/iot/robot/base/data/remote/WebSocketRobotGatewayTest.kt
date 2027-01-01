package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.drive.DriveCommand
import com.io.iot.robot.base.domain.drive.HeadCommand
import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.pairing.HomeAddress
import com.io.iot.robot.base.domain.robot.ConnectionError
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotConstants.Protocol
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.robotError
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WebSocketRobotGatewayTest {
    private val opened = mutableListOf<Pair<Long, FakeSocket>>()
    private val openedTo = mutableListOf<Endpoint>()
    private var reachable = true
    private var addresses = listOf("192.168.0.5")
    private val socket get() = opened.last().second

    private suspend fun TestScope.connected(
        token: Result<AccessToken> = Result.success(AccessToken("token")),
        ready: Boolean = true,
    ): WebSocketRobotGateway {
        val gateway =
            WebSocketRobotGateway(
                sockets = { endpoint, _ ->
                    openedTo += endpoint
                    check(reachable) { "refused" }
                    FakeSocket().also { opened += currentTime to it }
                },
                videos = { _, _ -> error("映像は VideoReceiverTest で試す") },
                endpoints = Endpoints({ addresses }, HomeAddress(allowDevelopment = false)),
                tokens = FakeTokens(token),
                scope = backgroundScope,
                nowMs = { currentTime },
            )
        gateway.connect(PairedRobot("robot-1", "ロボット", "robot-base.local", 8080))
        runCurrent()
        if (ready) {
            socket.giveStatus()
            runCurrent()
        }
        return gateway
    }

    /** 本体の代わりに、5 Hz の status を送り続ける。 */
    private fun TestScope.keepAlive() =
        backgroundScope.launch {
            while (true) {
                socket.giveStatus()
                kotlinx.coroutines.delay(200)
            }
        }

    @Test
    fun isConnectedOnlyAfterTheFirstStatus() =
        runTest {
            val gateway = connected(ready = false)
            assertEquals(ConnectionState.Connecting, gateway.connection.value)
            assertEquals(RobotError.NOT_CONNECTED, gateway.request(RobotRequest.AcquireControl("a")).robotError)
            gateway.drive(DriveCommand(0.1, 0.0))
            // 緊急停止だけは待たない
            val stop = async { gateway.request(RobotRequest.EmergencyStop("stop")) }
            runCurrent()
            assertEquals(listOf("ping", "safety.estop"), socket.types)
            socket.ack("stop")
            assertTrue(stop.await().isSuccess)

            socket.giveStatus()
            runCurrent()
            assertIs<ConnectionState.Connected>(gateway.connection.value)
            assertNotNull(gateway.status.value)
            assertEquals(Endpoint("192.168.0.5", 8080), openedTo.single())
        }

    @Test
    fun reconnectsWithGrowingIntervals() =
        runTest {
            val gateway = connected()
            reachable = false
            openedTo.clear()
            val start = currentTime
            socket.closeByRobot(null)
            runCurrent()
            val attempts = mutableListOf<Long>()
            for (attempt in 1..7) {
                assertEquals(ConnectionState.Reconnecting(attempt), gateway.connection.value)
                val count = openedTo.size
                while (openedTo.size == count) advanceTimeBy(100).also { runCurrent() }
                attempts += currentTime - start
            }
            assertEquals(listOf<Long>(500, 1500, 3500, 7500, 12500, 17500, 22500), attempts)
            // 前の値は、灰色で見せるために残す
            assertNotNull(gateway.status.value)

            reachable = true
            advanceTimeBy(5001)
            assertIs<ConnectionState.Reconnecting>(gateway.connection.value)
            socket.giveStatus()
            runCurrent()
            assertIs<ConnectionState.Connected>(gateway.connection.value)
            socket.closeByRobot(1001)
            runCurrent()
            // つながった後は、間隔を最初から数え直す
            assertEquals(ConnectionState.Reconnecting(1), gateway.connection.value)
        }

    private fun event(kind: String) = """{"v":1,"type":"event","at_ms":1,"kind":"$kind","code":null,"detail":null}"""

    @Test
    fun anUnknownEventDoesNotStopTheOthers() =
        runTest {
            val gateway = connected()
            val kinds = mutableListOf<String>()
            backgroundScope.launch { gateway.events.collect { kinds += it.kind } }
            runCurrent()
            socket.give(event("future.kind"))
            socket.give("""{"v":1,"type":"future.type","at_ms":1}""")
            socket.give(event("patrol.finished"))
            socket.giveStatus("mode" to "MANUAL")
            runCurrent()
            assertEquals(listOf("future.kind", "patrol.finished"), kinds)
            assertEquals(Mode.MANUAL, gateway.status.value?.mode)
            assertEquals(ConnectionState.Connected(null), gateway.connection.value)
        }

    @Test
    fun aDisconnectionAfterThePowerNoticeIsNotAFault() =
        runTest {
            val gateway = connected()
            socket.give(event("power.shutdown"))
            runCurrent()
            assertEquals(ConnectionState.Connected(null, poweringOff = true), gateway.connection.value)
            reachable = false
            socket.closeByRobot(1001)
            runCurrent()
            assertEquals(ConnectionState.Reconnecting(1, poweredOff = true), gateway.connection.value)
            advanceTimeBy(501)
            assertEquals(ConnectionState.Reconnecting(2, poweredOff = true), gateway.connection.value)

            // 充電してつながったら消す。その後の切断は、いつもの切断として見せる
            reachable = true
            advanceTimeBy(1000)
            runCurrent()
            socket.giveStatus()
            runCurrent()
            assertEquals(ConnectionState.Connected(null), gateway.connection.value)
            socket.closeByRobot(null)
            runCurrent()
            assertEquals(ConnectionState.Reconnecting(1), gateway.connection.value)
        }

    @Test
    fun aSilentConnectionAfterThePowerNoticeIsNotAFault() =
        runTest {
            val gateway = connected()
            socket.give(event("power.shutdown"))
            advanceTimeBy(3001)
            assertEquals(ConnectionState.Reconnecting(1, poweredOff = true), gateway.connection.value)
        }

    @Test
    fun givesUpOnlyForTheListedCodes() =
        runTest {
            val fatal =
                mapOf(
                    Protocol.WS_CLOSE_UNAUTHORIZED to ConnectionError.UNAUTHORIZED,
                    Protocol.WS_CLOSE_VERSION_MISMATCH to ConnectionError.PROTOCOL_MISMATCH,
                    Protocol.WS_CLOSE_TOO_MANY_CLIENTS to ConnectionError.TOO_MANY_CLIENTS,
                )
            for ((code, cause) in fatal) {
                val gateway = connected()
                val count = opened.size
                socket.closeByRobot(code)
                advanceTimeBy(60_000)
                assertEquals(ConnectionState.Failed(cause), gateway.connection.value)
                assertEquals(count, opened.size)
            }
            for (code in listOf(Protocol.WS_CLOSE_IDLE, 1000, 1001, 1006, null)) {
                val gateway = connected()
                socket.closeByRobot(code)
                runCurrent()
                assertEquals(ConnectionState.Reconnecting(1), gateway.connection.value, "$code")
                gateway.disconnect()
            }
        }

    @Test
    fun givesUpWithoutConnectingWhenItMustNot() =
        runTest {
            addresses = listOf("192.168.0.5", "203.0.113.1")
            val outside = connected(ready = false)
            assertEquals(ConnectionState.Failed(ConnectionError.ADDRESS_NOT_ALLOWED), outside.connection.value)
            addresses = listOf("192.168.0.5")
            for ((error, cause) in listOf(
                RobotError.UNAUTHORIZED to ConnectionError.UNAUTHORIZED,
                RobotError.SECRET_UNREADABLE to ConnectionError.SECRET_UNREADABLE,
                RobotError.NOT_SUPPORTED to ConnectionError.NOT_SUPPORTED,
            )) {
                val gateway = connected(robotFailure(error), ready = false)
                assertEquals(ConnectionState.Failed(cause), gateway.connection.value)
            }
            assertTrue(openedTo.isEmpty())
        }

    @Test
    fun aSilentConnectionIsLostAfterThreeSeconds() =
        runTest {
            val gateway = connected()
            advanceTimeBy(2999)
            assertIs<ConnectionState.Connected>(gateway.connection.value)
            advanceTimeBy(2)
            assertEquals(ConnectionState.Reconnecting(1), gateway.connection.value)
            // 操縦の正常な終了（1000）と取り違えさせない
            assertEquals(Protocol.WS_CLOSE_IDLE, socket.closedWith)
        }

    @Test
    fun keepsOnlyTheLatestCommand() =
        runTest {
            val gateway = connected()
            val gate = Channel<Unit>(Channel.UNLIMITED)
            socket.gate = gate
            gateway.drive(DriveCommand(0.01, 0.0))
            runCurrent()
            repeat(5) { gateway.drive(DriveCommand(0.1 + it / 100.0, 0.0)) }
            repeat(5) { gateway.head(HeadCommand(it.toDouble(), 0.0)) }
            val stop = async { gateway.request(RobotRequest.EmergencyStop("stop")) }
            runCurrent()
            repeat(10) { gate.trySend(Unit) }
            runCurrent()
            // 送信が詰まっていても、緊急停止が先に出る
            assertEquals(listOf("ping", "drive", "safety.estop", "drive", "head"), socket.types)
            val drives = socket.ofType("drive")
            assertEquals(listOf("0.01", "0.14"), drives.map { it.getValue("linear_mps").jsonPrimitive.content })
            assertEquals(listOf("1", "2"), drives.map { it.getValue("seq").jsonPrimitive.content })
            assertEquals(
                "1",
                socket
                    .ofType("head")
                    .single()
                    .getValue("seq")
                    .jsonPrimitive.content,
            )
            stop.cancel()
        }

    @Test
    fun holdsCommandsWhileNothingArrives() =
        runTest {
            val gateway = connected()
            advanceTimeBy(601)
            gateway.drive(DriveCommand(0.1, 0.0))
            gateway.head(HeadCommand(1.0, 0.0))
            runCurrent()
            assertTrue(socket.ofType("drive").isEmpty() && socket.ofType("head").isEmpty())
            gateway.drive(DriveCommand.ZERO)
            runCurrent()
            assertEquals(1, socket.ofType("drive").size)
        }

    @Test
    fun doesNotCarryCommandsToTheNextConnection() =
        runTest {
            val gateway = connected()
            val pending = async { gateway.request(RobotRequest.StopMode("a")) }
            runCurrent()
            socket.closeByRobot(null)
            assertEquals(RobotError.NOT_CONNECTED, pending.await().robotError)
            gateway.drive(DriveCommand(0.1, 0.0))
            advanceTimeBy(501)
            socket.giveStatus()
            advanceTimeBy(100)
            assertEquals(2, opened.size)
            assertEquals(listOf("ping"), socket.types)
            gateway.drive(DriveCommand(0.1, 0.0))
            runCurrent()
            assertEquals(
                "1",
                socket
                    .ofType("drive")
                    .single()
                    .getValue("seq")
                    .jsonPrimitive.content,
            )
        }

    @Test
    fun answersMatchTheirRequests() =
        runTest {
            val gateway = connected()
            keepAlive()
            val first = async { gateway.request(RobotRequest.AcquireControl("a")) }
            val second = async { gateway.request(RobotRequest.StopMode("b")) }
            val silent = async { gateway.request(RobotRequest.StopMode("c")) }
            runCurrent()
            socket.ack("b", error = "NOT_CONTROLLER")
            socket.ack("a", error = "SOMETHING_NEW")
            assertEquals(RobotError.UNKNOWN, first.await().robotError)
            assertEquals(RobotError.NOT_CONTROLLER, second.await().robotError)
            assertEquals(RobotError.NO_RESPONSE, silent.await().robotError)
        }

    @Test
    fun showsTheMedianOfFiveRoundTrips() =
        runTest {
            val gateway = connected()
            keepAlive()
            for (delayMs in listOf(900L, 10, 20, 30, 40, 50)) {
                val count = socket.ofType("ping").size
                while (socket.ofType("ping").size == count) advanceTimeBy(1).also { runCurrent() }
                advanceTimeBy(delayMs)
                val sentAt = socket.ofType("ping").last().getValue("t")
                socket.give("""{"v":1,"type":"pong","t":$sentAt}""")
                runCurrent()
            }
            assertEquals(ConnectionState.Connected(30), gateway.connection.value)
        }

    @Test
    fun disconnectingIsANormalClosure() =
        runTest {
            val gateway = connected()
            gateway.disconnect()
            assertEquals(1000, socket.closedWith)
            assertEquals(ConnectionState.Disconnected, gateway.connection.value)
            assertNull(gateway.status.value)
            advanceTimeBy(60_000)
            assertEquals(1, opened.size)
        }
}

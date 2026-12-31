package com.io.iot.robot.base.presentation

import com.io.iot.robot.base.domain.drive.DriveCommand
import com.io.iot.robot.base.domain.drive.StickInput
import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.domain.robot.robotFailure
import com.io.iot.robot.base.presentation.app.AppViewModel
import com.io.iot.robot.base.presentation.app.Screen
import com.io.iot.robot.base.presentation.drive.DriveIntent
import com.io.iot.robot.base.presentation.drive.DrivePhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DriveViewModelTest {
    private val gateway = FakeGateway()
    private val forward = StickInput(0.0, 1.0)

    private fun TestScope.connected() =
        appViewModel(backgroundScope, gateway).also {
            it.connect.open(robot)
            runCurrent()
            gateway.connection.value = ConnectionState.Connected(20)
            gateway.status.value = status()
            runCurrent()
        }

    private fun moves(): Boolean = gateway.drives.any { it != DriveCommand.ZERO }

    private fun TestScope.staysStill() {
        gateway.drives.clear()
        advanceTimeBy(3000)
        assertTrue(gateway.drives.isEmpty(), "${gateway.drives}")
    }

    @Test
    fun startsOnlyWithReleasedSticks() =
        runTest {
            val drive = connected().drive
            drive.handle(DriveIntent.MoveHead(StickInput.CENTER, touching = true))
            runCurrent()
            assertTrue(drive.state.value.readyToStart && !drive.state.value.canStart)
            drive.handle(DriveIntent.Start)
            runCurrent()
            assertTrue(gateway.requests.isEmpty())

            drive.handle(DriveIntent.MoveHead(StickInput.CENTER, touching = false))
            drive.handle(DriveIntent.Start)
            advanceTimeBy(100)
            assertEquals(DrivePhase.DRIVING, drive.state.value.phase)
            assertIs<RobotRequest.AcquireControl>(gateway.requests[0])
            assertIs<RobotRequest.StartMode>(gateway.requests[1])
            drive.handle(DriveIntent.MoveDrive(forward, touching = true))
            advanceTimeBy(100)
            assertEquals(0.3, gateway.drives.last().linearMps, 1e-9)
        }

    @Test
    fun doesNotResumeAfterReconnecting() =
        runTest {
            val drive = connected().drive
            drive.handle(DriveIntent.Start)
            drive.handle(DriveIntent.MoveDrive(forward, touching = true))
            advanceTimeBy(500)
            assertTrue(moves())
            gateway.connection.value = ConnectionState.Reconnecting(1)
            runCurrent()
            assertEquals(DriveCommand.ZERO, gateway.drives.last())
            assertEquals(DrivePhase.IDLE, drive.state.value.phase)
            // 前の値は残るが、操作はできない
            assertTrue(!drive.state.value.fresh && !drive.state.value.canStart)
            gateway.connection.value = ConnectionState.Connected(20)
            val sent = gateway.requests.size
            staysStill()
            assertEquals(sent, gateway.requests.size)
        }

    @Test
    fun stopsWhenTheRobotLeavesManual() =
        runTest {
            val drive = connected().drive
            drive.handle(DriveIntent.Start)
            drive.handle(DriveIntent.MoveDrive(forward, touching = true))
            advanceTimeBy(500)
            gateway.status.value = status(safety = SafetyState.SAFE_STOP, reasons = setOf(StopReason.CLIFF))
            runCurrent()
            assertEquals(DrivePhase.IDLE, drive.state.value.phase)
            staysStill()
            gateway.status.value = status()
            staysStill()
        }

    @Test
    fun backgroundEndsDriving() =
        runTest {
            val app = connected()
            app.drive.handle(DriveIntent.Start)
            app.drive.handle(DriveIntent.MoveDrive(forward, touching = true))
            advanceTimeBy(500)
            app.onBackground()
            runCurrent()
            assertEquals(DriveCommand.ZERO, gateway.drives.last())
            assertIs<RobotRequest.StopMode>(gateway.requests[gateway.requests.size - 2])
            assertIs<RobotRequest.ReleaseControl>(gateway.requests.last())
            staysStill()
        }

    @Test
    fun backgroundWhileStartingNeverDrives() =
        runTest {
            val app = connected()
            val started = CompletableDeferred<Result<Unit>>()
            gateway.answer = { if (it is RobotRequest.StartMode) started.await() else Result.success(Unit) }
            app.drive.handle(DriveIntent.Start)
            runCurrent()
            assertEquals(DrivePhase.STARTING, app.drive.state.value.phase)
            app.onBackground()
            started.complete(Result.success(Unit))
            advanceTimeBy(500)
            assertTrue(gateway.drives.isEmpty())
            assertTrue(gateway.requests.any { it is RobotRequest.StopMode })
        }

    @Test
    fun acknowledgesOnlyWhatWasShown() =
        runTest {
            val drive = connected().drive
            val shown = setOf(StopReason.APP_ESTOP, StopReason.COMM_LOST, StopReason.LOW_BATTERY, StopReason.UNKNOWN)
            gateway.answer =
                {
                    if (it is RobotRequest.AcknowledgeStop) {
                        robotFailure(
                            RobotError.REASON_REMAINS,
                        )
                    } else {
                        Result.success(Unit)
                    }
                }
            // 押した後に増えた理由は送らない
            gateway.status.value = status(safety = SafetyState.E_STOP, reasons = shown + StopReason.CLIFF)
            drive.handle(DriveIntent.Acknowledge(shown))
            runCurrent()
            val sent = gateway.requests.filterNot { it is RobotRequest.AcquireControl }
            assertEquals(setOf(StopReason.COMM_LOST), assertIs<RobotRequest.AcknowledgeStop>(sent.single()).reasons)
            assertEquals(RobotError.REASON_REMAINS, drive.state.value.notice)

            // 解除と確認は、別の操作
            gateway.requests.clear()
            drive.handle(DriveIntent.Release)
            runCurrent()
            assertIs<RobotRequest.ReleaseEmergencyStop>(gateway.requests.single())
        }

    @Test
    fun anotherControllerIsReported() =
        runTest {
            val drive = connected().drive
            gateway.status.value = status(controller = Controller.OTHER)
            gateway.answer = { robotFailure(RobotError.CONTROL_BUSY) }
            drive.handle(DriveIntent.Start)
            runCurrent()
            assertIs<RobotRequest.AcquireControl>(gateway.requests.single())
            assertEquals(RobotError.CONTROL_BUSY, drive.state.value.notice)
            assertTrue(gateway.drives.isEmpty())
        }

    @Test
    fun emergencyStopContinuesOnOtherScreens() =
        runTest {
            val app = connected()
            gateway.answer = { robotFailure(RobotError.NOT_CONNECTED) }
            app.stopNow()
            advanceTimeBy(300)
            app.openSettings()
            assertEquals(Screen.SETTINGS, app.state.value.screen)
            advanceTimeBy(5000)
            val stops = gateway.requests.filterIsInstance<RobotRequest.EmergencyStop>()
            assertTrue(stops.size > 20 && stops.toSet().size == 1, "${stops.size}")
        }

    @Test
    fun leavingClosesNormally() =
        runTest {
            val app = connected()
            app.drive.handle(DriveIntent.Start)
            advanceTimeBy(300)
            app.back()
            runCurrent()
            assertEquals(ConnectionState.Disconnected, gateway.connection.value)
            assertEquals(Screen.CONNECT, app.state.value.screen)
            staysStill()
        }

    @Test
    fun aWrongCodeIsSentOnlyOnce() =
        runTest {
            val stores = FakeStores(saved = emptyList())
            val app = appViewModel(backgroundScope, gateway, stores)
            app.openPairing()
            stores.paired = { robotFailure(RobotError.PAIRING_FAILED) }
            repeat(10) {
                app.pairing.onText(QR)
                runCurrent()
            }
            assertEquals(1, stores.pairCount)
            app.pairing.retry()
            stores.paired = { Result.success(AccessToken("t")) }
            app.pairing.onText(QR)
            runCurrent()
            assertEquals(Screen.DRIVE, app.state.value.screen)
        }

    @Test
    fun remembersTheNewAddressOfAKnownRobot() =
        runTest {
            val stores = FakeStores()
            val app = appViewModel(backgroundScope, gateway, stores)
            app.connect.setAddress("192.168.0.9:8081")
            app.connect.openAddress()
            runCurrent()
            assertEquals(
                "192.168.0.9" to 8081,
                stores.robots.value
                    .single()
                    .run { host to port },
            )
            assertEquals(Screen.DRIVE, app.state.value.screen)
        }

    private fun undelivered() {
        gateway.answer =
            { if (it is RobotRequest.EmergencyStop) robotFailure(RobotError.NO_RESPONSE) else Result.success(Unit) }
    }

    private fun stops() = gateway.requests.count { it is RobotRequest.EmergencyStop }

    @Test
    fun askingBeforeDisconnectingKeepsSending() =
        runTest {
            val app = connected()
            undelivered()
            app.stopNow()
            advanceTimeBy(1500)
            app.back()
            app.back()
            advanceTimeBy(1000)
            assertTrue(app.state.value.confirmingDisconnect)
            assertEquals(Screen.DRIVE, app.state.value.screen)
            assertIs<ConnectionState.Connected>(gateway.connection.value)
            val asked = stops()
            advanceTimeBy(1000)
            assertTrue(stops() > asked, "stopped sending while asking")

            app.answerDisconnect(false)
            advanceTimeBy(1000)
            assertTrue(!app.state.value.confirmingDisconnect)
            assertTrue(stops() > asked + 5, "stopped sending after the answer")

            // 切断を選んだときだけ、やめる
            app.back()
            runCurrent()
            app.answerDisconnect(true)
            runCurrent()
            assertEquals(ConnectionState.Disconnected, gateway.connection.value)
            assertEquals(Screen.CONNECT, app.state.value.screen)
            val last = stops()
            advanceTimeBy(1000)
            assertEquals(last, stops())
        }

    @Test
    fun theQuestionDisappearsWhenTheStopIsDelivered() =
        runTest {
            val app = connected()
            undelivered()
            app.stopNow()
            advanceTimeBy(1500)
            app.back()
            runCurrent()
            assertTrue(app.state.value.confirmingDisconnect)
            gateway.answer = { Result.success(Unit) }
            advanceTimeBy(500)
            assertTrue(!app.state.value.confirmingDisconnect)
            // 古い問いへの答えとして、切断しない
            assertEquals(Screen.DRIVE, app.state.value.screen)
            app.back()
            runCurrent()
            assertEquals(Screen.CONNECT, app.state.value.screen)
        }

    @Test
    fun unpairingAlsoAsksWhileTheStopIsNotDelivered() =
        runTest {
            val stores = FakeStores()
            val app = appViewModel(backgroundScope, gateway, stores)
            app.connect.open(robot)
            gateway.connection.value = ConnectionState.Connected(20)
            gateway.status.value = status()
            undelivered()
            app.stopNow()
            app.openSettings()
            app.settings.remove(robot)
            advanceTimeBy(1500)
            assertTrue(app.state.value.confirmingDisconnect)
            app.answerDisconnect(false)
            runCurrent()
            assertEquals(listOf(robot), stores.robots.value)
            assertTrue(!app.settings.state.value.removing)
            app.settings.remove(robot)
            runCurrent()
            app.answerDisconnect(true)
            runCurrent()
            assertTrue(stores.robots.value.isEmpty())
        }

    @Test
    fun returnsTheLeaseAfterOnlyAcknowledging() =
        runTest {
            for (leave in listOf<(AppViewModel) -> Unit>(
                { it.onBackground() },
                { it.openSettings() },
                { it.back() },
            )) {
                val app = connected()
                gateway.status.value = status(safety = SafetyState.SAFE_STOP, reasons = setOf(StopReason.CLIFF))
                app.drive.handle(DriveIntent.Acknowledge(setOf(StopReason.CLIFF)))
                runCurrent()
                gateway.requests.clear()
                leave(app)
                runCurrent()
                assertIs<RobotRequest.ReleaseControl>(gateway.requests.single())
            }
        }

    @Test
    fun leavingWhileWaitingForTheAnswerReturnsTheLease() =
        runTest {
            val app = connected()
            gateway.status.value = status(safety = SafetyState.SAFE_STOP, reasons = setOf(StopReason.CLIFF))
            gateway.answer = { if (it is RobotRequest.AcquireControl) awaitCancellation() else Result.success(Unit) }
            app.drive.handle(DriveIntent.Acknowledge(setOf(StopReason.CLIFF)))
            runCurrent()
            assertTrue(app.drive.state.value.answering)
            app.onBackground()
            runCurrent()
            assertIs<RobotRequest.ReleaseControl>(gateway.requests.last())
            assertTrue(!app.drive.state.value.answering)
        }

    @Test
    fun storageFailuresAreShown() =
        runTest {
            val stores = FakeStores()
            stores.stored = robotFailure(RobotError.STORAGE_FAILED)
            stores.damaged.value = true
            val app = appViewModel(backgroundScope, gateway, stores)
            runCurrent()
            assertTrue(app.connect.state.value.damaged)
            app.settings.setMaxLinearMps(0.2)
            runCurrent()
            assertEquals(RobotError.STORAGE_FAILED, app.settings.state.value.error)
            app.openPairing()
            app.pairing.onText(QR)
            runCurrent()
            assertEquals(RobotError.STORAGE_FAILED, app.pairing.state.value.error)
        }
}

package com.io.iot.robot.base.presentation

import com.io.iot.robot.base.domain.patrol.RunResult
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotEvent
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.domain.robot.robotFailure
import com.io.iot.robot.base.presentation.app.AppViewModel
import com.io.iot.robot.base.presentation.app.Screen
import com.io.iot.robot.base.presentation.common.RobotTab
import com.io.iot.robot.base.presentation.drive.DriveIntent
import com.io.iot.robot.base.presentation.patrol.PatrolFailure
import com.io.iot.robot.base.presentation.patrol.PatrolOperation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PatrolViewModelTest {
    private val gateway = FakeGateway()
    private val actions = FakeActions().apply { saved += warn }
    private val routes = FakeRoutes(sampleRoute)
    private val history = FakeHistory()

    private fun TestScope.opened(): AppViewModel =
        appViewModel(backgroundScope, gateway, actions = actions, routes = routes, history = history).also {
            it.connect.open(robot)
            runCurrent()
            gateway.connection.value = ConnectionState.Connected(20)
            gateway.status.value = status()
            it.openTab(RobotTab.PATROL)
            runCurrent()
        }

    private fun patrolling(
        index: Int = 1,
        runId: String = "run-1",
        controller: Controller = Controller.NONE,
    ) = status(mode = Mode.PATROL, controller = controller, patrol = progress(index, runId = runId))

    private fun TestScope.started(): AppViewModel =
        opened().also {
            it.patrol.start()
            runCurrent()
            gateway.status.value = patrolling(controller = Controller.SELF)
            runCurrent()
        }

    private val AppViewModel.now get() = patrol.state.value

    private val sentModes get() = gateway.requests.filterIsInstance<RobotRequest.StartMode>().map { it.mode }

    private val stops get() = gateway.requests.count { it is RobotRequest.StopMode }

    @Test
    fun takesTheLeaseBeforeStarting() =
        runTest {
            val app = started()
            assertTrue(gateway.requests[0] is RobotRequest.AcquireControl)
            assertEquals(Mode.PATROL, (gateway.requests[1] as RobotRequest.StartMode).mode)
            assertFalse(app.now.starting)
            assertEquals("玄関", app.now.progress?.waypointName)
        }

    @Test
    fun unsavedChangesMustBeSettledFirst() =
        runTest {
            val app = opened()
            app.route.remove("b")
            app.patrol.start()
            runCurrent()
            assertTrue(app.now.confirmingChanges)
            app.patrol.answerChanges()
            app.route.discard()
            runCurrent()
            // 答えただけでは走り出さない
            assertEquals(emptyList(), sentModes)
            app.patrol.start()
            runCurrent()
            assertEquals(listOf(Mode.PATROL), sentModes)
        }

    @Test
    fun aRouteChangedByAnotherDeviceIsShownInsteadOfRun() =
        runTest {
            val app = opened()
            routes.saveFromAnother(sampleRoute.remove("b"))
            app.patrol.start()
            runCurrent()
            assertEquals(emptyList(), sentModes)
            assertTrue(app.now.routeReplaced)
            assertEquals(1, app.route.state.value.editing.waypoints.size)
            app.patrol.start()
            runCurrent()
            assertEquals(listOf(Mode.PATROL), sentModes)
        }

    @Test
    fun aRouteSavedAfterTheCheckIsShownInsteadOfRun() =
        runTest {
            val app = opened()
            gateway.answer = { request ->
                if (request is RobotRequest.StartMode) {
                    // 確かめてから要求が届くまでの間に、ほかの端末が保存した
                    routes.saveFromAnother(sampleRoute.remove("b"))
                    robotFailure(RobotError.REVISION_CONFLICT)
                } else {
                    Result.success(Unit)
                }
            }
            app.patrol.start()
            advanceTimeBy(5000)
            assertTrue(app.now.routeReplaced && !app.now.starting)
            assertNull(app.now.failure)
            assertEquals(1, app.route.state.value.editing.waypoints.size)
            // 新しいルートを見せるだけで、自動では始め直さない
            assertEquals(listOf(Mode.PATROL), sentModes)
        }

    @Test
    fun doesNotStartWithoutReadingTheRoute() =
        runTest {
            val app = opened()
            routes.answer = { robotFailure(RobotError.NO_RESPONSE) }
            app.patrol.start()
            runCurrent()
            assertEquals(emptyList(), sentModes)
            assertEquals(PatrolFailure(PatrolOperation.START, RobotError.NO_RESPONSE), app.now.failure)
        }

    @Test
    fun leavingWhilePreparingDoesNotStart() =
        runTest {
            val app = opened()
            val reply = CompletableDeferred<Result<Unit>>()
            routes.answer = { reply.await() }
            app.patrol.start()
            runCurrent()
            assertTrue(app.now.starting)
            app.onBackground()
            runCurrent()
            reply.complete(Result.success(Unit))
            runCurrent()
            assertFalse(app.now.starting)
            assertEquals(emptyList(), sentModes)
        }

    @Test
    fun blockedStartsSendNothing() =
        runTest {
            val app = opened()
            for (blocked in listOf(
                status(safety = SafetyState.SAFE_STOP),
                status(controller = Controller.OTHER),
                status(mode = Mode.MANUAL),
            )) {
                gateway.status.value = blocked
                app.patrol.start()
                runCurrent()
            }
            assertTrue(gateway.requests.none { it is RobotRequest.StartMode || it is RobotRequest.AcquireControl })
        }

    @Test
    fun leavingTheScreenKeepsThePatrolAndReturnsTheLease() =
        runTest {
            val app = started()
            app.onBackground()
            runCurrent()
            for (tab in listOf(RobotTab.DRIVE, RobotTab.ACTIONS, RobotTab.HISTORY, RobotTab.PATROL)) {
                app.openTab(tab)
                runCurrent()
            }
            app.openSettings()
            runCurrent()
            assertEquals(0, stops)
            assertEquals(1, gateway.requests.count { it is RobotRequest.ReleaseControl })
            assertTrue(app.now.patrolling)
        }

    @Test
    fun cleaningUpAnEarlierDriveDoesNotStopThePatrol() =
        runTest {
            val app = opened()
            app.openTab(RobotTab.DRIVE)
            runCurrent()
            app.drive.handle(DriveIntent.Start)
            runCurrent()
            // 接続が切れて操縦が終わり、つなぎ直すと、ほかの端末が巡回を始めていた
            gateway.connection.value = ConnectionState.Disconnected
            runCurrent()
            gateway.status.value = patrolling()
            gateway.connection.value = ConnectionState.Connected(20)
            runCurrent()
            val before = stops
            app.openTab(RobotTab.PATROL)
            runCurrent()
            assertEquals(before, stops)
        }

    @Test
    fun stoppingTakesTheLeaseAgain() =
        runTest {
            val app = started()
            app.onBackground()
            runCurrent()
            gateway.requests.clear()
            history.onRobot += run(result = RunResult.CANCELLED)
            app.patrol.stop()
            runCurrent()
            assertTrue(gateway.requests[0] is RobotRequest.AcquireControl)
            assertTrue(gateway.requests[1] is RobotRequest.StopMode)
            assertEquals(
                RunResult.CANCELLED,
                app.now.ended
                    ?.details
                    ?.run
                    ?.result,
            )
            assertNull(app.now.failure)
        }

    @Test
    fun aRefusedOrUnansweredStopIsNotShownAsStopped() =
        runTest {
            val app = started()
            for (error in listOf(RobotError.CONTROL_BUSY, RobotError.NO_RESPONSE)) {
                app.onBackground()
                runCurrent()
                gateway.answer = { robotFailure(error) }
                app.patrol.stop()
                advanceTimeBy(5000)
                assertEquals(PatrolFailure(PatrolOperation.STOP, error), app.now.failure)
                assertTrue(app.now.patrolling && !app.now.stopping)
                assertNull(app.now.ended)
                gateway.answer = { Result.success(Unit) }
            }
        }

    @Test
    fun anAcceptedStopWithoutAChangeOfModeIsNotShownAsStopped() =
        runTest {
            val app = started()
            gateway.answer = { request ->
                // 応答だけ返り、mode は変わらない
                if (request is RobotRequest.StopMode) robotFailure(RobotError.INVALID_STATE) else Result.success(Unit)
            }
            app.patrol.stop()
            advanceTimeBy(5000)
            assertNotNull(app.now.failure)
            assertNull(app.now.ended)
        }

    @Test
    fun theEndIsDecidedByTheMode() =
        runTest {
            val app = started()
            history.onRobot += run()
            gateway.events.tryEmit(finished())
            runCurrent()
            assertNull(app.now.ended)
            gateway.status.value = status(mode = Mode.UNKNOWN)
            runCurrent()
            assertNull(app.now.ended)
            gateway.status.value = status()
            runCurrent()
            assertEquals("run-1", app.now.ended?.runId)
            assertEquals(
                RunResult.COMPLETED,
                app.now.ended
                    ?.details
                    ?.run
                    ?.result,
            )
            // 結果と一緒に、履歴にも取り込む
            assertEquals(
                1,
                app.history.state.value.history.runs.size,
            )
        }

    @Test
    fun theResultIsFoundWithoutEventsOrAnId() =
        runTest {
            val app = opened()
            history.onRobot += listOf(run("run-9", RunResult.RETURN_FAILED), run("run-1"))
            gateway.status.value = status(mode = Mode.PATROL)
            runCurrent()
            gateway.status.value = status()
            runCurrent()
            assertEquals(
                "run-9",
                app.now.ended
                    ?.details
                    ?.run
                    ?.id,
            )
        }

    @Test
    fun aPatrolShorterThanAStatusStillShowsItsResult() =
        runTest {
            val app = opened()
            history.onRobot += run(result = RunResult.RETURN_FAILED)
            gateway.events.tryEmit(finished(code = "return_failed"))
            runCurrent()
            assertEquals(
                RunResult.RETURN_FAILED,
                app.now.ended
                    ?.details
                    ?.run
                    ?.result,
            )
        }

    @Test
    fun anEndDuringADisconnectionIsShownAfterReconnecting() =
        runTest {
            val app = started()
            gateway.connection.value = ConnectionState.Disconnected
            runCurrent()
            assertTrue(app.now.patrolling && !app.now.fresh)
            history.onRobot += run()
            gateway.status.value = status()
            gateway.connection.value = ConnectionState.Connected(20)
            runCurrent()
            assertEquals("run-1", app.now.ended?.runId)
        }

    @Test
    fun reopeningTheSameRobotFindsThePatrolStillRunning() =
        runTest {
            val app = started()
            app.back()
            app.back()
            runCurrent()
            assertEquals(Screen.CONNECT, app.state.value.screen)
            assertEquals(0, stops)
            app.connect.open(robot)
            gateway.status.value = patrolling(index = 2)
            gateway.connection.value = ConnectionState.Connected(20)
            app.openTab(RobotTab.PATROL)
            runCurrent()
            assertEquals("キッチン", app.now.progress?.waypointName)
            history.onRobot += run(result = RunResult.CANCELLED)
            app.patrol.stop()
            runCurrent()
            assertEquals(1, stops)
            assertFalse(app.now.patrolling)
        }

    @Test
    fun unsavedVisitsAreReported() =
        runTest {
            val app = started()
            history.onRobot += run()
            gateway.events.tryEmit(RobotEvent(0, "patrol.visit", "not_saved", "run-1"))
            gateway.status.value = status()
            runCurrent()
            assertEquals(true, app.now.ended?.lacksVisits)
            // 知らせが届かなくても、地点の数から気づく
            history.onRobot[0] = run("run-2", visits = listOf(visit(0)))
            gateway.status.value = patrolling(runId = "run-2")
            runCurrent()
            assertNull(app.now.ended)
            gateway.status.value = status()
            runCurrent()
            assertEquals("run-2", app.now.ended?.runId)
            assertEquals(true, app.now.ended?.lacksVisits)
        }

    @Test
    fun theStopReasonStaysAfterItIsAcknowledged() =
        runTest {
            val app = started()
            history.onRobot += run(result = RunResult.SAFETY_STOP)
            gateway.status.value = status(safety = SafetyState.SAFE_STOP, reasons = setOf(StopReason.CLIFF))
            runCurrent()
            gateway.status.value = status()
            runCurrent()
            assertEquals(setOf(StopReason.CLIFF), app.now.ended?.reasons)
        }

    @Test
    fun anUnreadableResultCanBeReadAgain() =
        runTest {
            val app = started()
            history.onRobot += run()
            history.answer = { robotFailure(RobotError.NO_RESPONSE) }
            gateway.status.value = status()
            runCurrent()
            assertEquals(RobotError.NO_RESPONSE, app.now.ended?.error)
            history.answer = { Result.success(Unit) }
            app.patrol.readAgain()
            runCurrent()
            assertNotNull(app.now.ended?.details)
            assertNull(app.now.ended?.error)
        }

    @Test
    fun photosAreNotReadWhileDriving() =
        runTest {
            val app = started()
            app.openTab(RobotTab.DRIVE)
            runCurrent()
            history.onRobot += run()
            gateway.status.value = status()
            runCurrent()
            assertNotNull(app.now.ended?.details)
            assertTrue(history.cached.value.isEmpty())
        }
}

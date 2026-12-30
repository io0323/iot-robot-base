package com.io.iot.robot.base.presentation

import com.io.iot.robot.base.domain.patrol.RouteRule
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import com.io.iot.robot.base.presentation.app.AppViewModel
import com.io.iot.robot.base.presentation.common.RobotTab
import com.io.iot.robot.base.presentation.patrol.RouteFailure
import com.io.iot.robot.base.presentation.patrol.RouteOperation
import com.io.iot.robot.base.presentation.patrol.RouteUiState
import com.io.iot.robot.base.presentation.patrol.RouteViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RouteViewModelTest {
    private val gateway = FakeGateway()
    private val actions = FakeActions().apply { saved += warn }
    private val routes = FakeRoutes(sampleRoute)

    private fun TestScope.opened(): AppViewModel =
        appViewModel(backgroundScope, gateway, actions = actions, routes = routes).also {
            it.connect.open(robot)
            runCurrent()
            gateway.connection.value = ConnectionState.Connected(20)
            gateway.status.value = status()
            it.openTab(RobotTab.PATROL)
            runCurrent()
        }

    private val AppViewModel.now get() = route.state.value

    private fun AppViewModel.rename(name: String) = route.change("a") { it.copy(name = name) }

    @Test
    fun savesTheEditedRoute() =
        runTest {
            val app = opened()
            assertEquals(sampleRoute, app.now.editing)
            assertFalse(app.now.changed)
            app.route.add("寝室")
            app.route.move(
                app.now.editing.waypoints
                    .last()
                    .id,
                -2,
            )
            assertTrue(app.now.canSave)
            app.route.save()
            runCurrent()
            assertEquals(listOf("寝室", "玄関", "キッチン"), routes.saved.waypoints.map { it.name })
            assertEquals(4, app.now.saved?.revision)
            assertFalse(app.now.changed)
        }

    @Test
    fun problemsAreFoundBeforeSaving() =
        runTest {
            val app = opened()
            app.route.change("b") { it.copy(markerId = 1) }
            val rules = listOf("a", "b").map { row -> app.now.problemsOf(row).map { it.rule } }
            assertTrue(rules.any { RouteRule.MARKER_USED_TWICE in it }, "$rules")
            assertFalse(app.now.canSave)
            app.route.save()
            runCurrent()
            assertEquals(sampleRoute, routes.saved)
        }

    @Test
    fun aVanishedWarningActionIsShownOnItsRow() =
        runTest {
            val app = opened()
            actions.saved.clear()
            app.route.refresh()
            runCurrent()
            assertEquals(listOf(RouteRule.WARN_MISSING), app.now.problemsOf("a").map { it.rule })
        }

    @Test
    fun aConflictKeepsTheEditAndReadingAgainDropsIt() =
        runTest {
            val app = opened()
            app.rename("この端末")
            val theirs = sampleRoute.change("a") { it.copy(name = "ほかの端末") }
            routes.saveFromAnother(theirs)
            app.route.save()
            runCurrent()
            assertTrue(app.now.conflict)
            assertEquals(
                "この端末",
                app.now.editing.waypoints
                    .first()
                    .name,
            )
            assertEquals(theirs.waypoints, routes.saved.waypoints)
            assertFalse(app.now.canSave)
            app.route.takeTheirs()
            runCurrent()
            assertEquals(routes.saved, app.now.editing)
            assertFalse(app.now.conflict || app.now.changed)
        }

    @Test
    fun keepingTheEditCanBeSavedOverTheirs() =
        runTest {
            val app = opened()
            app.rename("この端末")
            routes.saveFromAnother(sampleRoute.remove("b"))
            app.route.save()
            runCurrent()
            app.route.keepMine()
            runCurrent()
            assertTrue(app.now.changed && app.now.canSave)
            app.route.save()
            runCurrent()
            assertEquals(listOf("この端末", "キッチン"), routes.saved.waypoints.map { it.name })
        }

    /** 応答を待つ間に、別の機体へつなぎ替える。 */
    private fun TestScope.switchWhile(
        app: AppViewModel,
        operation: () -> Unit,
    ) {
        val reply = CompletableDeferred<Result<Unit>>()
        routes.answer = { reply.await() }
        operation()
        runCurrent()
        assertTrue(app.now.saving)
        app.back()
        app.back()
        runCurrent()
        app.connect.open(robot.copy(robotId = "robot-base-02"))
        runCurrent()
        assertNull(app.now.saved)
        reply.complete(Result.success(Unit))
        runCurrent()
    }

    @Test
    fun aSaveAnsweredAfterSwitchingRobotsIsNotShown() =
        runTest {
            val app = opened()
            app.rename("前の機体")
            switchWhile(app) { app.route.save() }
            assertEquals(RouteUiState(), app.now)
        }

    @Test
    fun aRouteReadForAConflictIsNotShownOnAnotherRobot() =
        runTest {
            for (resolve in listOf(RouteViewModel::takeTheirs, RouteViewModel::keepMine)) {
                routes.answer = { Result.success(Unit) }
                val app = opened()
                app.rename("前の機体")
                routes.saveFromAnother(sampleRoute.remove("b"))
                app.route.save()
                runCurrent()
                assertTrue(app.now.conflict)
                switchWhile(app) { resolve(app.route) }
                assertEquals(RouteUiState(), app.now)
            }
        }

    @Test
    fun theConflictStaysWhenReadingFails() =
        runTest {
            val app = opened()
            app.rename("この端末")
            routes.saveFromAnother(sampleRoute.remove("b"))
            app.route.save()
            runCurrent()
            routes.answer = { robotFailure(RobotError.NO_RESPONSE) }
            app.route.takeTheirs()
            runCurrent()
            assertTrue(app.now.conflict)
            assertEquals(RouteFailure(RouteOperation.LOAD, RobotError.NO_RESPONSE), app.now.failure)
            assertEquals(
                "この端末",
                app.now.editing.waypoints
                    .first()
                    .name,
            )
        }

    @Test
    fun unsavedEditsSurviveTabsReadingAndReconnecting() =
        runTest {
            val app = opened()
            app.rename("この端末")
            app.openTab(RobotTab.DRIVE)
            app.openTab(RobotTab.PATROL)
            runCurrent()
            app.back()
            app.back()
            runCurrent()
            assertNull(app.state.value.robot)
            app.connect.open(robot)
            app.openTab(RobotTab.PATROL)
            runCurrent()
            assertEquals(
                "この端末",
                app.now.editing.waypoints
                    .first()
                    .name,
            )
            assertTrue(app.now.changed)
        }

    @Test
    fun readsAgainOnlyWhenTheConnectionComesBack() =
        runTest {
            opened()
            val before = routes.loadCount
            for (delay in 21..25) {
                gateway.connection.value = ConnectionState.Connected(delay)
                runCurrent()
            }
            assertEquals(before, routes.loadCount)
            gateway.connection.value = ConnectionState.Reconnecting(1)
            runCurrent()
            gateway.connection.value = ConnectionState.Connected(20)
            runCurrent()
            assertEquals(before + 1, routes.loadCount)
        }

    @Test
    fun anotherRobotStartsEmpty() =
        runTest {
            val app = opened()
            app.rename("この端末")
            app.connect.open(robot.copy(robotId = "robot-2"))
            assertNull(app.now.saved)
            assertTrue(
                app.now.editing.waypoints
                    .isEmpty(),
            )
        }

    @Test
    fun savingWhilePatrollingKeepsTheEdit() =
        runTest {
            val app = opened()
            app.rename("この端末")
            routes.answer = { robotFailure(RobotError.INVALID_STATE) }
            app.route.save()
            runCurrent()
            assertEquals(RouteFailure(RouteOperation.SAVE, RobotError.INVALID_STATE), app.now.failure)
            assertTrue(app.now.changed && !app.now.conflict)
        }

    @Test
    fun nothingCanBeChangedWhileSaving() =
        runTest {
            val app = opened()
            app.rename("この端末")
            val reply = CompletableDeferred<Result<Unit>>()
            routes.answer = { reply.await() }
            app.route.save()
            runCurrent()
            app.rename("保存中の変更")
            app.route.discard()
            assertEquals(
                "この端末",
                app.now.editing.waypoints
                    .first()
                    .name,
            )
            reply.complete(Result.success(Unit))
            runCurrent()
            assertEquals(
                "この端末",
                routes.saved.waypoints
                    .first()
                    .name,
            )
            assertFalse(app.now.changed || app.now.saving)
        }

    @Test
    fun nothingCanBeAddedBeforeReading() =
        runTest {
            routes.answer = { robotFailure(RobotError.NO_RESPONSE) }
            val app = opened()
            app.route.addHome("出発点")
            app.route.add("玄関")
            assertNull(app.now.editing.home)
            assertTrue(
                app.now.editing.waypoints
                    .isEmpty(),
            )
            assertFalse(app.now.canSave)
        }
}

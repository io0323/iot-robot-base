package com.io.iot.robot.base.domain.patrol

import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionPoint
import com.io.iot.robot.base.domain.action.SavedAction
import com.io.iot.robot.base.domain.robot.BatteryLevel
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.robotStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RouteTest {
    private val warn = SavedAction(ActionDefinition("warn", "警告", 1000), 1, builtin = true)
    private val joy =
        SavedAction(ActionDefinition("joy", "喜ぶ", 1000, drive = listOf(ActionPoint.Drive(0, 0.0, 0.0))), 1, true)
    private val route =
        Route.EMPTY
            .withHome("出発点")
            .add("a", "玄関", "warn")
            .add("b", "居間", "warn")
            .add("c", "寝室", "warn")

    private fun ids(route: Route) = route.waypoints.joinToString("") { it.id }

    @Test
    fun addsWaypointsWithFreeNumbers() {
        assertEquals(0, route.home?.markerId)
        assertEquals(listOf(1, 2, 3), route.waypoints.map { it.markerId })
        assertEquals(emptyList(), route.problems(listOf(warn, joy)))
        assertEquals(
            1,
            route
                .remove("a")
                .add("d", "台所", "warn")
                .waypoints
                .last()
                .markerId,
        )
        // 出発点は1つだけ
        assertEquals(route, route.withHome("別"))
        val full = (4..20).fold(route) { now, number -> now.add("p$number", "地点", "warn") }
        assertEquals(8, full.waypoints.size)
        assertFalse(full.canAdd)
    }

    @Test
    fun movesOnlyInsideTheList() {
        assertEquals("bac", ids(route.move("a", 1)))
        assertEquals("cab", ids(route.move("c", -2)))
        assertEquals("abc", ids(route.move("a", -1)))
        assertEquals("bca", ids(route.move("a", 9)))
        assertEquals("abc", ids(route.move("none", 1)))
    }

    @Test
    fun comparesWithoutTheRevision() {
        assertTrue(route.sameAs(route.copy(revision = 9)))
        assertFalse(route.sameAs(route.move("a", 1)))
        assertTrue(route.isComplete)
        assertFalse(route.copy(home = null).isComplete)
        assertFalse(route.copy(waypoints = emptyList()).isComplete)
    }

    @Test
    fun showsBothRowsThatShareANumber() {
        val shared = route.change("b") { it.copy(markerId = 0) }
        val expected =
            listOf(RoutePlace.Point(1), RoutePlace.Home).map { RouteProblem(RouteRule.MARKER_USED_TWICE, it) }
        assertEquals(expected, shared.problems(null))
        assertEquals(listOf("waypoints[1].marker_id", "home.marker_id"), expected.map { it.path })
    }

    @Test
    fun warningsMustExistAndNotDrive() {
        val changed = route.change("a") { it.copy(warnActionId = "gone") }.change("c") { it.copy(warnActionId = "joy") }
        val expected =
            listOf(
                RouteProblem(RouteRule.WARN_MISSING, RoutePlace.Point(0)),
                RouteProblem(RouteRule.WARN_DRIVES, RoutePlace.Point(2)),
            )
        assertEquals(expected, changed.problems(listOf(warn, joy)))
        // 一覧を読めない間は、消えたと決めつけない
        assertEquals(emptyList(), changed.problems(null))
        assertEquals(listOf(warn), listOf(warn, joy).forWarning())
    }

    @Test
    fun explainsWhyAPatrolCannotStart() {
        val ready = robotStatus()
        assertNull(patrolBlock(ready, route))
        assertNull(patrolBlock(ready.copy(controller = Controller.SELF), route))
        val cases =
            mapOf(
                PatrolBlock.NOT_CONNECTED to null,
                PatrolBlock.SAFETY to ready.copy(safety = SafetyState.UNKNOWN),
                PatrolBlock.OTHER_DEVICE to ready.copy(controller = Controller.OTHER),
                PatrolBlock.BUSY to ready.copy(mode = Mode.UNKNOWN),
                PatrolBlock.BATTERY_UNKNOWN to ready.copy(batteryLevel = BatteryLevel.UNKNOWN),
                PatrolBlock.BATTERY_LOW to ready.copy(batteryLevel = BatteryLevel.LOW),
            )
        cases.forEach { (block, status) -> assertEquals(block, patrolBlock(status, route)) }
        assertEquals(PatrolBlock.BATTERY_LOW, patrolBlock(ready.copy(batteryLevel = BatteryLevel.CRITICAL), route))
        assertEquals(PatrolBlock.ROUTE, patrolBlock(ready, null))
        assertEquals(PatrolBlock.ROUTE, patrolBlock(ready, Route.EMPTY))
    }
}

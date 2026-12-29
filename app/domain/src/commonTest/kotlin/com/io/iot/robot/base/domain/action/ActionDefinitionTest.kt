package com.io.iot.robot.base.domain.action

import com.io.iot.robot.base.domain.robot.RobotEvent
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal fun head(vararg points: Pair<Int, Double>) = points.map { ActionPoint.Head(it.first, it.second) }

internal fun drive(vararg points: Triple<Int, Double, Double>) =
    points.map { ActionPoint.Drive(it.first, it.second, it.third) }

internal val action = ActionDefinition(id = "wave", name = "自作", durationMs = 1000)

class ActionDefinitionTest {
    private fun rules(definition: ActionDefinition) = definition.problems().map { it.rule }

    private fun paths(definition: ActionDefinition) = definition.problems().map { it.path }

    @Test
    fun reportsEveryProblemWithItsPlace() {
        val broken =
            action.copy(
                id = "a/b",
                name = "",
                durationMs = 99,
                pan = head(0 to 80.01, 50 to 0.0, 60 to Double.NaN),
                tilt = head(0 to 0.0, 50 to 6.01, 50 to 6.0, 100 to -20.01),
                drive = drive(Triple(-50, 0.21, 0.0), Triple(50, -0.16, 1.01)),
            )
        assertEquals(
            listOf(
                "id",
                "name",
                "duration_ms",
                "tracks.head.pan[0].deg",
                "tracks.head.pan[2].t",
                "tracks.head.pan[2].deg",
                "tracks.head.tilt[3].deg",
                "tracks.drive[0].t",
                "tracks.drive[0].linear_mps",
                "tracks.drive[1].linear_mps",
                "tracks.drive[1].angular_rps",
                "tracks.head.tilt[2]",
                "tracks.head.tilt[3]",
                "tracks.head.pan[1]",
                "tracks.head.tilt[1]",
                "tracks.head.tilt[3]",
                "tracks.drive[1]",
            ),
            paths(broken),
        )
    }

    @Test
    fun countsCharactersLikeTheRobot() {
        assertEquals(emptyList(), rules(action.copy(name = "🤖".repeat(20))))
        assertEquals(listOf(ActionRule.NAME_LENGTH), rules(action.copy(name = "🤖".repeat(21))))
        assertEquals(listOf(ActionRule.NAME_CHARACTERS), rules(action.copy(name = "a\u0000")))
    }

    @Test
    fun idsArePlainNames() {
        listOf("nod", "a", "A-_9", "x".repeat(64)).forEach { assertTrue(isActionId(it), it) }
        listOf("", "x".repeat(65), "a/b", "..", "a b", "手", "nod\n").forEach { assertFalse(isActionId(it), it) }
    }

    @Test
    fun stepValuesChangeExactlyAtThePoint() {
        val points = head(100 to 1.0, 200 to 2.0)
        assertNull(points.latestAt(99.9))
        assertEquals(1.0, points.latestAt(100.0)?.deg)
        assertEquals(2.0, points.latestAt(900.0)?.deg)
        assertEquals(listOf(1.0, 1.5, 2.0), listOf(0.0, 150.0, 500.0).map(points::angleAt))
    }

    @Test
    fun poseFollowsTheDefinition() {
        // 半径 0.2 m の左回りの円を、半周だけ走ってから止まる
        val halfTurnMs = PI * 1000
        val circle =
            action.copy(
                durationMs = 30_000,
                pan = head(0 to 0.0, 1000 to 40.0),
                drive = drive(Triple(0, 0.2, 1.0), Triple(4000, 0.0, 0.0)),
                sound = listOf(ActionPoint.Sound(500, SoundClip.BEEP_OK)),
            )
        val half = circle.poseAt(halfTurnMs)
        assertTrue(abs(half.xM) < 1e-9 && abs(half.yM - 0.4) < 1e-9, "$half")
        assertEquals(PI, half.headingRad, 1e-9)
        assertEquals(20.0, circle.poseAt(500.0).panDeg)
        assertEquals(circle.poseAt(4000.0).xM, circle.poseAt(20_000.0).xM, 1e-12)
        assertNull(circle.poseAt(499.0).sound)
        assertEquals(SoundClip.BEEP_OK, circle.poseAt(500.0).sound)

        val still = action.poseAt(300.0)
        assertEquals(ActionPose(0.0, 0.0, 0.0, 0.0, 0.0, EyePattern.NORMAL, null), still)
        val back = action.copy(drive = drive(Triple(200, -0.1, 0.0), Triple(700, 0.0, 0.0)))
        assertEquals(-0.05, back.poseAt(1000.0).xM, 1e-12)
        assertEquals(0.0, back.poseAt(200.0).xM)
    }

    @Test
    fun readsHowThePlaybackEnded() {
        fun event(
            code: String?,
            kind: String = "action.finished",
            detail: String = "nod",
        ) = RobotEvent(0, kind, code, detail)
        val known = ActionEnding.entries - ActionEnding.UNKNOWN
        known.forEach { assertEquals(it, event(it.name.lowercase()).endingOf("nod")) }
        assertEquals(ActionEnding.UNKNOWN, event("exploded").endingOf("nod"))
        assertEquals(ActionEnding.UNKNOWN, event(null).endingOf("nod"))
        assertNull(event("completed", detail = "joy").endingOf("nod"))
        assertNull(event("completed", kind = "safety.changed").endingOf("nod"))
    }
}

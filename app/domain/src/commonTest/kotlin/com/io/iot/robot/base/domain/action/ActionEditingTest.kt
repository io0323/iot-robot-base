package com.io.iot.robot.base.domain.action

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ActionEditingTest {
    private val nod = action.copy(pan = head(0 to 0.0, 500 to 20.0, 1000 to 0.0))

    private fun times(
        definition: ActionDefinition,
        track: ActionTrack = ActionTrack.PAN,
    ) = definition.points(track).map { it.timeMs }

    @Test
    fun pointsSnapTo50Ms() {
        assertEquals(listOf(0, 0, 50, 50, 100), listOf(0.0, 24.9, 25.1, 74.0, 76.0).map(::snapTime))
        val added = nod.addPoint(ActionTrack.PAN, 263.0)
        assertEquals(listOf(0, 250, 500, 1000), times(added.definition))
        assertEquals(PointRef(ActionTrack.PAN, 1), added.point)
        // 足しただけでは、動きを変えない
        assertEquals(ActionPoint.Head(250, 10.0), added.definition.pan?.get(1))
        // 同じ時刻には足さない
        assertEquals(PointEdit(nod, PointRef(ActionTrack.PAN, 1)), nod.addPoint(ActionTrack.PAN, 510.0))
    }

    @Test
    fun pointsStayInsideTheAction() {
        val odd = nod.copy(durationMs = 1040)
        assertEquals(1000, odd.lastTimeMs)
        assertEquals(PointRef(ActionTrack.PAN, 2), odd.addPoint(ActionTrack.PAN, 9999.0).point)
        assertEquals(listOf(0, 500, 1000), times(odd.movePoint(PointRef(ActionTrack.PAN, 2), 9999.0).definition))
        assertEquals(listOf(0, 0, 1000), times(odd.movePoint(PointRef(ActionTrack.PAN, 1), -80.0).definition))
    }

    @Test
    fun everyTrackCanGetItsFirstPoint() {
        for (track in ActionTrack.entries) {
            val added = action.addPoint(track, 300.0)
            assertEquals(listOf(300), times(added.definition, track))
            assertTrue(added.definition.problems().isEmpty(), "$track")
            // 最後の点を消すと、帯もなくなる
            assertEquals(action, added.definition.removePoint(added.point))
        }
        val eyes = action.copy(eyes = listOf(ActionPoint.Eyes(0, EyePattern.HAPPY)))
        assertEquals(
            ActionPoint.Eyes(200, EyePattern.HAPPY),
            eyes
                .addPoint(ActionTrack.EYES, 200.0)
                .definition.eyes
                ?.get(1),
        )
    }

    @Test
    fun findsAFreeTimeForANewPoint() {
        assertEquals(550, nod.addPointAfter(ActionTrack.PAN, 500)?.run { times(definition)[point.index] })
        assertEquals(950, nod.addPointAfter(ActionTrack.PAN, 1000)?.run { times(definition)[point.index] })
        assertEquals(0, action.addPointAfter(ActionTrack.EYES, -1)?.run { times(definition, ActionTrack.EYES)[0] })
        val full = action.copy(durationMs = 100, pan = head(0 to 0.0, 50 to 0.0, 100 to 0.0))
        assertNull(full.addPointAfter(ActionTrack.PAN, 0))
    }

    @Test
    fun movingKeepsTheOrderAndFollowsThePoint() {
        val moved = nod.movePoint(PointRef(ActionTrack.PAN, 0), 700.0)
        assertEquals(listOf(500, 700, 1000), times(moved.definition))
        assertEquals(PointRef(ActionTrack.PAN, 1), moved.point)
        // 重なったら消さずに、不合格として示す
        val overlapped = nod.movePoint(PointRef(ActionTrack.PAN, 0), 500.0)
        assertEquals(3, times(overlapped.definition).size)
        val problem = overlapped.definition.problems().first()
        assertEquals(ActionProblem(ActionRule.TIME_ORDER, ActionTrack.PAN, overlapped.point.index), problem)
        // 重なった点があっても、足す値を計算できる
        assertEquals(
            3,
            overlapped.definition
                .addPoint(ActionTrack.PAN, 900.0)
                .point.index
                .plus(1),
        )
    }

    @Test
    fun changesOnlyTheValue() {
        val changed = nod.changePoint(PointRef(ActionTrack.PAN, 1), ActionPoint.Head(0, -10.0))
        assertEquals(ActionPoint.Head(500, -10.0), changed.pan?.get(1))
    }

    @Test
    fun shorteningKeepsThePointsOutside() {
        val short = nod.changeDuration(720.0)
        assertEquals(700, short.durationMs)
        assertEquals(nod.pan, short.pan)
        assertEquals(listOf(ActionProblem(ActionRule.AFTER_END, ActionTrack.PAN, 2)), short.problems())
        assertEquals(100, nod.changeDuration(0.0).durationMs)
        assertEquals(30_000, nod.changeDuration(99_999.0).durationMs)
    }

    @Test
    fun duplicatesFitTheNameLimit() {
        assertEquals("自作のコピー", action.duplicate("new", "のコピー").name)
        val long = action.copy(name = "🤖".repeat(20)).duplicate("new", "のコピー")
        assertEquals("🤖".repeat(16) + "のコピー", long.name)
        assertEquals(emptyList(), long.problems())
    }

    @Test
    fun undoesUpTo50Changes() {
        var history = ActionHistory(action)
        assertFalse(history.canUndo)
        assertEquals(history, history.undo())
        repeat(60) { history = history.edit(action.copy(name = "$it")) }
        repeat(50) { history = history.undo() }
        assertFalse(history.canUndo)
        assertEquals("9", history.current.name)
    }

    @Test
    fun aGestureIsOneChange() {
        var history = ActionHistory(action)
        for (name in listOf("a", "ab", "abc")) history = history.edit(action.copy(name = name), gesture = "name")
        history = history.edit(history.current)
        history = history.edit(history.current.copy(durationMs = 500))
        history = history.edit(history.current.copy(name = "abcd"), gesture = "name")
        history = history.undo().undo()
        assertEquals("abc", history.current.name)
        assertEquals(action, history.undo().current)
        // 戻した後の変更は、前の続きにしない
        history = history.edit(history.current.copy(name = "x"), gesture = "name")
        assertEquals("abc", history.undo().current.name)
    }
}

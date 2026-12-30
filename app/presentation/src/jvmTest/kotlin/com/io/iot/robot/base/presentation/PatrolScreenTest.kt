package com.io.iot.robot.base.presentation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import com.io.iot.robot.base.domain.patrol.MissReason
import com.io.iot.robot.base.domain.patrol.PatrolBlock
import com.io.iot.robot.base.domain.patrol.Route
import com.io.iot.robot.base.domain.patrol.RunResult
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.PatrolPhase
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.domain.robot.robotFailure
import com.io.iot.robot.base.presentation.app.Screen
import com.io.iot.robot.base.presentation.common.RobotTab
import com.io.iot.robot.base.presentation.patrol.PatrolFailure
import com.io.iot.robot.base.presentation.patrol.PatrolOperation
import com.io.iot.robot.base.presentation.patrol.RouteFailure
import com.io.iot.robot.base.presentation.patrol.RouteOperation
import com.io.iot.robot.base.presentation.patrol.stepsFor
import com.io.iot.robot.base.presentation.patrol.text
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val CAUTION = "ロボットが自分で走ります。床と周りを確認してください"

@OptIn(ExperimentalTestApi::class)
internal class PatrolScreenTest : UiTest() {
    init {
        actions.saved += warn
        routes.saved = sampleRoute
        history.jpeg = sampleJpeg()
    }

    private fun patrolling(controller: Controller = Controller.SELF) =
        status(mode = Mode.PATROL, controller = controller, patrol = progress(index = 2))

    private fun portrait(
        fontScale: Float = 1f,
        tab: RobotTab = RobotTab.PATROL,
        test: DesktopComposeUiTest.() -> Unit,
    ) = show(width = 360, height = 740, fontScale = fontScale) {
        connect()
        app.openTab(tab)
        waitForIdle()
        test()
    }

    private fun DesktopComposeUiTest.click(text: String) {
        onNodeWithText(text).performScrollTo().performClick()
        waitForIdle()
    }

    private fun DesktopComposeUiTest.press(description: String) {
        onNodeWithContentDescription(description).performScrollTo().performClick()
        waitForIdle()
    }

    /** 途中で切れず、緊急停止ボタンにも隠れない。 */
    private fun DesktopComposeUiTest.checkWhole(
        node: SemanticsNodeInteraction,
        what: String,
    ) {
        val visible = bounds(node.assertIsDisplayed())
        val whole = node.fetchSemanticsNode().size
        assertEquals(whole.height.toFloat(), visible.height, 1f, "$what is cut off")
        assertEquals(whole.width.toFloat(), visible.width, 1f, "$what is cut off")
        assertTrue(!visible.overlaps(bounds(stopButton())), "$what is under the stop button")
    }

    @Test
    fun theFirstRouteCanBeMadeAndStarted() {
        routes.saved = Route.EMPTY
        portrait {
            onNodeWithText("出発点と地点を登録すると、巡回を始められます").assertIsDisplayed()
            onNodeWithText("巡回を始める").assertIsNotEnabled()
            click("出発点を登録する")
            click("地点を足す")
            onNodeWithText("名前").performScrollTo().performTextReplacement("玄関")
            onNodeWithText("温度の上限（℃）").performScrollTo().performTextReplacement("３０")
            waitForIdle()
            click("本体に保存")
            val saved = routes.saved
            assertEquals(0 to 1, saved.home?.markerId to saved.waypoints.single().markerId)
            assertEquals("玄関" to 30.0, saved.waypoints.single().let { it.name to it.tempMax })
            onNodeWithText(CAUTION).performScrollTo().assertIsDisplayed()
            onNodeWithText("巡回を始める").assertIsEnabled().performClick()
            waitForIdle()
            assertTrue(gateway.requests.any { it is RobotRequest.StartMode && it.mode == Mode.PATROL })
        }
    }

    @Test
    fun showsAndEditsTheRoute() =
        portrait {
            onNodeWithText("温度 5〜30 ℃").assertExists()
            save("patrol-route")
            press("玄関を変更")
            save("patrol-route-edit")
            onNodeWithText("温度の下限（℃）").performScrollTo().performTextReplacement("")
            waitForIdle()
            assertNull(
                app.route.state.value.editing.waypoints
                    .first()
                    .tempMin,
            )
            onNodeWithText("温度の下限（℃）").performTextReplacement("-")
            waitForIdle()
            onNodeWithText("数字を入れてください").assertExists()
            press("玄関を閉じる")
            press("玄関を下へ")
            assertEquals(
                listOf("キッチン", "玄関"),
                app.route.state.value.editing.waypoints
                    .map { it.name },
            )
            press("玄関を上へ")
            press("キッチンを外す")
            assertEquals(
                listOf("玄関"),
                app.route.state.value.editing.waypoints
                    .map { it.name },
            )
        }

    @Test
    fun rowsCanBeReorderedByLongPress() =
        portrait {
            onNodeWithText("1. 玄関").performScrollTo().performTouchInput {
                down(center)
                advanceEventTime(1000)
                repeat(20) { moveBy(Offset(0f, 20f)) }
                up()
            }
            waitForIdle()
            assertEquals(
                listOf("キッチン", "玄関"),
                app.route.state.value.editing.waypoints
                    .map { it.name },
            )
            // 並べ替えても、本体の設定はまだ変わらない
            assertEquals(sampleRoute, routes.saved)
        }

    @Test
    fun draggingPassesARowAtItsHalf() {
        val heights = listOf(100f, 100f, 200f)
        assertEquals(0, stepsFor(40f, 0, heights))
        assertEquals(1, stepsFor(60f, 0, heights))
        assertEquals(1, stepsFor(190f, 0, heights))
        assertEquals(2, stepsFor(900f, 0, heights))
        assertEquals(-1, stepsFor(-60f, 1, heights))
        assertEquals(0, stepsFor(-900f, 0, heights))
    }

    @Test
    fun problemsAreShownOnTheirRows() =
        portrait {
            app.route.change("b") { it.copy(markerId = 1, tempMin = 30.0, tempMax = 5.0) }
            waitForIdle()
            onAllNodesWithText("同じマーカー番号が、ほかの行にもあります。別の番号にしてください")[0].assertExists()
            onNodeWithText("温度の下限が、上限より高くなっています").assertExists()
            onNodeWithText("本体に保存").assertIsNotEnabled()
            onNodeWithText("1. 玄関").performScrollTo()
            save("patrol-route-invalid")
        }

    @Test
    fun changesAreSettledBeforeStarting() =
        portrait {
            app.route.change("a") { it.copy(name = "寝室") }
            waitForIdle()
            click("巡回を始める")
            onNodeWithText("保存していない変更があります。始める前に、保存するか、変更を捨ててください").assertIsDisplayed()
            save("patrol-unsaved")
            click("保存する")
            assertEquals(
                "寝室",
                routes.saved.waypoints
                    .first()
                    .name,
            )
            assertTrue(gateway.requests.none { it is RobotRequest.StartMode })
            onNodeWithText("巡回を始める").assertIsEnabled()
        }

    @Test
    fun aConflictLetsPeopleChoose() =
        portrait {
            app.route.change("a") { it.copy(name = "寝室") }
            routes.saveFromAnother(sampleRoute.remove("b"))
            waitForIdle()
            click("本体に保存")
            onNodeWithText("編集を続ける").assertExists()
            save("patrol-conflict")
            click("読み直す")
            assertEquals(1, app.route.state.value.editing.waypoints.size)
        }

    @Test
    fun progressIsShownForAnyDevice() =
        portrait {
            gateway.status.value = patrolling()
            waitForIdle()
            onNodeWithText("2/2 キッチンへ移動中").assertIsDisplayed()
            save("patrol-progress")
            gateway.status.value = patrolling(Controller.OTHER)
            waitForIdle()
            onNodeWithText("ほかの端末が操縦権を持っています", substring = true).assertIsDisplayed()
            val returning = progress(phase = PatrolPhase.RETURNING)
            gateway.status.value = status(mode = Mode.PATROL, patrol = returning)
            waitForIdle()
            onNodeWithText("出発点へ戻っています").assertIsDisplayed()
            gateway.connection.value = ConnectionState.Connecting
            waitForIdle()
            onNodeWithText("中止").assertIsNotEnabled()
            onNodeWithText("つながる前の様子です", substring = true).assertIsDisplayed()
        }

    @Test
    fun stoppingShowsWhetherItWorked() =
        portrait {
            gateway.status.value = patrolling(Controller.OTHER)
            gateway.answer = { robotFailure(RobotError.CONTROL_BUSY) }
            waitForIdle()
            onNodeWithText("中止").performClick()
            waitForIdle()
            checkWhole(
                onNodeWithText("ほかの端末が操縦権を持っているため、中止できませんでした。右上の緊急停止は使えます"),
                "the refusal",
            )
            save("patrol-stop-refused")
            gateway.answer = { Result.success(Unit) }
            history.onRobot += run(result = RunResult.CANCELLED, visits = listOf(visit(0)))
            onNodeWithText("中止").performClick()
            waitForIdle()
            onNodeWithText("巡回を中止しました").assertIsDisplayed()
        }

    @Test
    fun theResultIsShownInWords() =
        portrait {
            for (result in RunResult.entries) {
                val visits = listOf(visit(0), visit(1, MissReason.BLOCKED))
                history.onRobot.clear()
                history.onRobot += run(result.name, result, visits, earlyReturn = result == RunResult.COMPLETED)
                gateway.status.value = status(mode = Mode.PATROL, patrol = progress(runId = result.name))
                waitForIdle()
                gateway.status.value = status()
                waitForIdle()
                checkWhole(onNodeWithText(text(result.text)), "$result")
                onNodeWithText("キッチン：途中がふさがれていました").assertIsDisplayed()
                if (result == RunResult.COMPLETED) {
                    onNodeWithText("電池が少ないため、早めに戻りました").assertIsDisplayed()
                    save("patrol-result")
                }
            }
        }

    @Test
    fun missingRecordsAndStopReasonsAreShownWithTheResult() =
        portrait {
            history.onRobot += run(result = RunResult.SAFETY_STOP, visits = listOf(visit(1)))
            gateway.status.value = patrolling()
            waitForIdle()
            gateway.status.value = status(safety = SafetyState.SAFE_STOP, reasons = setOf(StopReason.CLIFF))
            waitForIdle()
            onNodeWithText("一部の地点を保存できませんでした").assertExists()
            onNodeWithText("途中で止まりました").assertExists()
            onNodeWithText("確認しました").assertExists()
            save("patrol-safety-stop")
        }

    @Test
    fun everyReasonHasItsWords() {
        val blocks = PatrolBlock.entries.map { text(it.text) }
        assertEquals(blocks.size, blocks.toSet().size)
        for (error in RobotError.entries) {
            PatrolOperation.entries.forEach { assertTrue(text(PatrolFailure(it, error).text).isNotBlank()) }
            RouteOperation.entries.forEach { assertTrue(text(RouteFailure(it, error).text).isNotBlank()) }
        }
        assertEquals(
            "巡回が終わってから保存してください",
            text(RouteFailure(RouteOperation.SAVE, RobotError.INVALID_STATE).text),
        )
        val results = RunResult.entries.map { text(it.text) }
        assertEquals(results.size, results.toSet().size)
    }

    @Test
    fun stopWorksEverywhere() {
        val places = mutableSetOf<Rect>()
        for (fontScale in listOf(1f, 2f)) {
            portrait(fontScale) {
                fun check(where: String) {
                    waitForIdle()
                    gateway.answer = { Result.success(Unit) }
                    places += checkStopWorks("$where x$fontScale")
                    onNode(isDialog()).assertDoesNotExist()
                    onNode(isPopup()).assertDoesNotExist()
                }
                history.onRobot.clear()
                history.onRobot += run()
                check("route")
                gateway.status.value = patrolling()
                check("progress")
                app.route.open("a")
                app.route.change("a") { it.copy(name = "", markerId = 2) }
                check("editing with problems")
                app.route.change("a") { it.copy(name = "寝室", markerId = 5) }
                routes.saveFromAnother(sampleRoute.remove("b"))
                app.route.save()
                check("conflict")
                app.route.takeTheirs()
                gateway.answer = { robotFailure(RobotError.NO_RESPONSE) }
                app.patrol.stop()
                check("stop failed")
                app.openTab(RobotTab.HISTORY)
                check("history")
                app.history.openRun("run-1")
                check("run")
                app.openTab(RobotTab.ACTIONS)
                check("actions")
                app.openSettings()
                app.history.askDelete(true)
                check("asking to delete")
                app.openTab(RobotTab.PATROL)
                gateway.status.value = status()
                check("result")
                app.route.remove("a")
                app.patrol.start()
                check("asking about changes")
            }
        }
        assertEquals(1, places.size, "$places")
    }

    @Test
    fun largeTextHidesNothingImportant() {
        for ((width, height) in listOf(360 to 740, 640 to 360)) {
            show(width, height, fontScale = 2f) {
                connect(patrolling())
                app.openTab(RobotTab.PATROL)
                waitForIdle()
                checkWhole(onNodeWithText("中止"), "cancel at $width x $height")
                checkStopWorks("progress at $width x $height")
                if (width == 360) save("patrol-progress-large-text")
                app.route.change("b") { it.copy(tempMin = 30.0, tempMax = 5.0) }
                waitForIdle()
                val reason = onNodeWithText("温度の下限が、上限より高くなっています").performScrollTo()
                checkWhole(reason, "reason at $width x $height")
                checkWhole(onNodeWithText("中止"), "cancel while editing at $width x $height")
                if (width == 360) save("patrol-route-invalid-large-text")
            }
        }
    }

    @Test
    fun historyIsShownWithPhotos() {
        history.onRobot += run("run-2", clockSynced = false, visits = listOf(visit(0), visit(1, MissReason.NOT_FOUND)))
        history.onRobot += run("run-1", RunResult.POWER_LOSS)
        portrait(tab = RobotTab.HISTORY) {
            onNodeWithText("時刻が合っていない可能性があります").assertExists()
            onNodeWithText("途中で電源が切れました").assertExists()
            save("history")
            app.history.openRun("run-2")
            waitUntil(timeoutMillis = 5000) {
                onAllNodesWithPhoto("玄関の写真")
            }
            onNodeWithText("着けませんでした（マーカーが見つかりません）").assertExists()
            save("history-run")
            onNodeWithText("一覧へ戻る").performClick()
            waitForIdle()
            onAllNodesWithText("詳しく見る")[0].assertExists()
        }
    }

    private fun DesktopComposeUiTest.onAllNodesWithPhoto(description: String): Boolean =
        runCatching { onNodeWithContentDescription(description).fetchSemanticsNode() }.isSuccess

    @Test
    fun cachedHistoryIsReadWithoutTheStopButton() {
        history.cache(listOf(run().withPhotos("photo-0")))
        show(width = 360, height = 740) {
            press("ミマワリの履歴を見る")
            assertEquals(Screen.HISTORY, app.state.value.screen)
            stopButton().assertDoesNotExist()
            onNodeWithText("つながっていないため", substring = true).assertIsDisplayed()
            onNodeWithText("最後に取り込んだ時刻", substring = true).assertIsDisplayed()
            save("history-offline")
            onNodeWithText("詳しく見る").performClick()
            waitUntil(timeoutMillis = 5000) { onAllNodesWithPhoto("玄関の写真") }
            onNodeWithText("写真は、まだこの端末に取り込んでいません").assertExists()
            stopButton().assertDoesNotExist()
            save("history-offline-run")
        }
    }

    @Test
    fun deletingIsConfirmedInsideTheScreen() {
        history.onRobot += run()
        portrait(tab = RobotTab.HISTORY) {
            app.openSettings()
            waitForIdle()
            click("履歴と写真をすべて消す")
            assertEquals(1, history.onRobot.size)
            save("settings-delete")
            history.answer = { robotFailure(RobotError.INVALID_STATE) }
            click("すべて消す")
            onNodeWithText("巡回中は消せません。巡回が終わってから、もう一度押してください").assertExists()
            assertEquals(1, app.history.state.value.history.runs.size)
            history.answer = { Result.success(Unit) }
            click("履歴と写真をすべて消す")
            click("すべて消す")
            onNodeWithText("本体とこの端末から消しました").assertExists()
            assertTrue(history.onRobot.isEmpty())
            onNodeWithText("映像").assertDoesNotExist()
        }
    }
}

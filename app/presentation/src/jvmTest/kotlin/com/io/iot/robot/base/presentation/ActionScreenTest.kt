package com.io.iot.robot.base.presentation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionEnding
import com.io.iot.robot.base.domain.action.ActionPoint
import com.io.iot.robot.base.domain.action.ActionTrack
import com.io.iot.robot.base.domain.action.EyePattern
import com.io.iot.robot.base.domain.action.PointRef
import com.io.iot.robot.base.domain.action.SoundClip
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotEvent
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.domain.robot.robotFailure
import com.io.iot.robot.base.domain.safety.EmergencyStopState
import com.io.iot.robot.base.presentation.actions.ActionFailure
import com.io.iot.robot.base.presentation.actions.ActionOperation
import com.io.iot.robot.base.presentation.actions.text
import com.io.iot.robot.base.presentation.app.Screen
import com.io.iot.robot.base.presentation.common.RobotTab
import com.io.iot.robot.base.presentation.common.text
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val nod =
    ActionDefinition(
        id = "nod",
        name = "うなずく",
        durationMs = 1200,
        tilt =
            listOf(
                ActionPoint.Head(0, 0.0),
                ActionPoint.Head(300, -15.0),
                ActionPoint.Head(600, 10.0),
                ActionPoint.Head(1200, 0.0),
            ),
        eyes = listOf(ActionPoint.Eyes(0, EyePattern.HAPPY)),
        sound = listOf(ActionPoint.Sound(300, SoundClip.BEEP_OK)),
    )

private val joy =
    ActionDefinition(
        id = "joy",
        name = "喜ぶ",
        durationMs = 3000,
        pan = listOf(ActionPoint.Head(0, 0.0), ActionPoint.Head(500, 30.0), ActionPoint.Head(1500, -30.0)),
        drive =
            listOf(
                ActionPoint.Drive(0, 0.1, 0.8),
                ActionPoint.Drive(1500, 0.1, -0.8),
                ActionPoint.Drive(3000, 0.0, 0.0),
            ),
        eyes = listOf(ActionPoint.Eyes(0, EyePattern.HAPPY), ActionPoint.Eyes(1500, EyePattern.BLINK)),
        sound = listOf(ActionPoint.Sound(500, SoundClip.MELODY_HAPPY)),
    )

@OptIn(ExperimentalTestApi::class)
internal class ActionScreenTest : UiTest() {
    private val own = joy.copy(id = "wave", name = "喜ぶのコピー")

    init {
        actions.saved += listOf(nod, joy, own)
    }

    private fun portrait(
        fontScale: Float = 1f,
        test: DesktopComposeUiTest.() -> Unit,
    ) = show(width = 360, height = 740, fontScale = fontScale) {
        connect()
        app.openTab(RobotTab.ACTIONS)
        waitForIdle()
        test()
    }

    private fun item(id: String) =
        app.actions.state.value.items
            .first { it.definition.id == id }

    private fun DesktopComposeUiTest.edit(id: String = "wave") {
        app.editAction(item(id))
        waitForIdle()
    }

    private fun DesktopComposeUiTest.play(name: String = "うなずく") {
        onNodeWithContentDescription("${name}を再生").performScrollTo().performClick()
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
    fun listsBuiltinAndOwnActions() =
        portrait {
            onNodeWithText("標準のアクション").assertExists()
            onNodeWithText("自作のアクション").assertExists()
            // 標準は、変更と削除の代わりに複製だけを出す
            onNodeWithContentDescription("うなずくを複製").assertExists()
            onNodeWithContentDescription("うなずくを編集").assertDoesNotExist()
            onNodeWithContentDescription("うなずくを削除").assertDoesNotExist()
            onNodeWithContentDescription("喜ぶのコピーを編集").assertExists()
            onNodeWithContentDescription("喜ぶのコピーを削除").assertExists()
            save("actions")
        }

    @Test
    fun playsAndStops() =
        portrait {
            play()
            onNodeWithText("「うなずく」を再生しています").assertIsDisplayed()
            onNodeWithContentDescription("喜ぶを再生").assertIsNotEnabled()
            save("actions-playing")
            onNodeWithText("止める").performClick()
            waitForIdle()
            assertTrue(gateway.requests.last() is RobotRequest.StopMode)
            assertTrue(gateway.requests.none { it is RobotRequest.EmergencyStop })
        }

    @Test
    fun explainsEveryEnding() =
        portrait {
            for (ending in ActionEnding.entries - ActionEnding.UNKNOWN) {
                // 一覧の一番下のものを再生しても、案内が見える
                play("喜ぶのコピー")
                gateway.events.tryEmit(RobotEvent(0, "action.finished", ending.name.lowercase(), "wave"))
                gateway.status.value = gateway.status.value?.copy(mode = Mode.IDLE)
                waitForIdle()
                val expected = "「喜ぶのコピー」：${text(ending.text)}"
                checkWhole(onNodeWithText(expected), "$ending")
                if (ending == ActionEnding.BLOCKED) save("actions-blocked")
            }
            val texts = ActionEnding.entries.map { text(it.text) }
            assertEquals(texts.size, texts.toSet().size)
        }

    @Test
    fun explainsEveryFailure() {
        for (operation in ActionOperation.entries) {
            for (error in RobotError.entries) {
                assertTrue(text(ActionFailure(operation, error).text).isNotBlank())
            }
        }
    }

    @Test
    fun askingToDeleteDoesNotDelete() =
        portrait {
            onNodeWithContentDescription("喜ぶのコピーを削除").performScrollTo().performClick()
            waitForIdle()
            assertEquals(3, actions.saved.size)
            onNodeWithText("やめる").performScrollTo().performClick()
            waitForIdle()
            assertEquals(3, actions.saved.size)
            onNodeWithContentDescription("喜ぶのコピーを削除").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("削除する").performScrollTo().performClick()
            waitForIdle()
            assertEquals(listOf(nod, joy), actions.saved)
        }

    @Test
    fun stopReasonsCanBeAnsweredHere() =
        portrait {
            onNodeWithContentDescription("喜ぶのコピーを再生").performScrollTo()
            gateway.status.value = status(safety = SafetyState.SAFE_STOP, reasons = setOf(StopReason.CLIFF))
            waitForIdle()
            checkWhole(onNodeWithText(text(StopReason.CLIFF.text.title)), "the reason")
            onNodeWithContentDescription("うなずくを再生").performScrollTo().assertIsNotEnabled()
            onNodeWithText("確認しました").performScrollTo().performClick()
            waitForIdle()
            assertTrue(gateway.requests.any { it is RobotRequest.AcknowledgeStop })
        }

    @Test
    fun stopWorksEverywhere() {
        val places = mutableSetOf<Rect>()
        for (fontScale in listOf(1f, 2f)) {
            portrait(fontScale) {
                fun check(where: String) {
                    places += checkStopWorks("$where x$fontScale")
                    // 別の窓は、緊急停止ボタンを覆う
                    onNode(isDialog()).assertDoesNotExist()
                    onNode(isPopup()).assertDoesNotExist()
                }
                check("list")
                app.actions.askDelete("wave")
                waitForIdle()
                check("asking to delete")
                app.actions.askDelete(null)
                app.actions.play(nod)
                waitForIdle()
                check("playing")
                gateway.status.value = status()
                edit()
                check("editor")
                app.edit.select(PointRef(ActionTrack.DRIVE, 1))
                app.edit.setName("")
                waitForIdle()
                check("editor with problems")
                app.edit.requestClose()
                waitForIdle()
                onNodeWithText("変更を捨てる").assertIsDisplayed()
                check("asking to close")
                app.edit.continueEditing()
                app.edit.setName("名前")
                app.edit.setPreviewing(true)
                waitForIdle()
                onNodeWithText("ロボットは動きません").assertIsDisplayed()
                check("preview")
            }
        }
        assertEquals(1, places.size, "$places")
    }

    @Test
    fun stopWorksWhileAskingToDisconnect() =
        portrait {
            gateway.answer = { robotFailure(RobotError.NO_RESPONSE) }
            stopButton().performClick()
            app.openTab(RobotTab.DRIVE)
            app.back()
            waitForIdle()
            val question = "緊急停止が届いていません。切断すると送れなくなります"
            checkWhole(onNodeWithText(question), "the question")
            val sent = gateway.requests.count { it is RobotRequest.EmergencyStop }
            waitUntil(timeoutMillis = 3000) { gateway.requests.count { it is RobotRequest.EmergencyStop } > sent + 2 }
            stopButton().assertIsDisplayed().assertIsEnabled()
            onNodeWithText("送り続ける").performClick()
            waitForIdle()
            onNodeWithText(question).assertDoesNotExist()
            assertTrue(gateway.connection.value is ConnectionState.Connected)
            app.back()
            waitForIdle()
            onNodeWithText("切断する").performClick()
            waitForIdle()
            assertEquals(Screen.CONNECT, app.state.value.screen)
        }

    @Test
    fun theDisconnectQuestionFitsWithLargeText() {
        for (fontScale in listOf(1f, 2f)) {
            show(width = 800, fontScale = fontScale) {
                connect()
                gateway.answer = { robotFailure(RobotError.NO_RESPONSE) }
                stopButton().performClick()
                waitUntil(timeoutMillis = 3000) { app.emergencyStop.state.value == EmergencyStopState.NOT_DELIVERED }
                app.back()
                waitForIdle()
                checkWhole(onNodeWithText("送り続ける"), "keep sending x$fontScale")
                checkWhole(onNodeWithText("切断する"), "disconnect x$fontScale")
                save(if (fontScale == 1f) "disconnect-question" else "disconnect-question-large-text")
            }
        }
    }

    @Test
    fun problemsAreShownWithWordsAndMarks() =
        portrait {
            edit()
            onNodeWithText("本体に保存").assertIsNotEnabled()
            save("edit")
            app.edit.select(PointRef(ActionTrack.PAN, 1))
            app.edit.setValue(ActionPoint.Head(0, 70.0), typed = false)
            waitForIdle()
            val first =
                app.edit.state.value!!
                    .problems
                    .first()
            assertEquals("tracks.head.pan[1]", first.path)
            onNodeWithContentDescription("直すところのある首の左右の点、0.50秒、70度").assertExists()
            onNodeWithText("本体に保存").assertIsNotEnabled()
            save("edit-invalid")
            onNodeWithText("元に戻す").performClick()
            app.edit.setName("名前")
            waitForIdle()
            onNodeWithText("本体に保存").assertIsEnabled().performClick()
            waitForIdle()
            assertEquals("名前", actions.saved.last().name)
            assertEquals(Screen.ACTIONS, app.state.value.screen)
        }

    @Test
    fun pointsCanBeEditedByDragging() =
        portrait {
            edit()
            val point = onNodeWithContentDescription("首の左右の点、0.50秒、30度").performScrollTo()
            point.performTouchInput {
                down(center)
                repeat(10) { moveBy(Offset(10f, 0f)) }
                up()
            }
            waitForIdle()
            val moved =
                app.edit.state.value!!
                    .definition.pan!![1]
            assertTrue(moved.timeMs in 550..1450 && moved.timeMs % 50 == 0, "$moved")
            app.edit.undo()
            waitForIdle()
            assertEquals(
                own,
                app.edit.state.value!!
                    .definition,
            )
            // 帯を長押しすると足せる
            onNodeWithContentDescription("首の左右の点、0.50秒、30度").performTouchInput {
                down(center + Offset(120f, 0f))
                advanceEventTime(1000)
                up()
            }
            waitForIdle()
            assertEquals(
                4,
                app.edit.state.value!!
                    .definition.pan!!
                    .size,
            )
        }

    @Test
    fun pointsCanBeEditedWithoutDragging() =
        portrait {
            edit()
            onNodeWithContentDescription("首の上下に点を足す").performScrollTo().performClick()
            waitForIdle()
            assertEquals(
                PointRef(ActionTrack.TILT, 0),
                app.edit.state.value!!
                    .selected,
            )
            onNodeWithText("角度（度）　左と上が正").performScrollTo().performTextReplacement("－12.5")
            onNodeWithContentDescription("時刻（秒）を増やす").performScrollTo().performClick()
            waitForIdle()
            val tilt =
                app.edit.state.value!!
                    .definition.tilt
            assertEquals(listOf(ActionPoint.Head(50, -12.5)), tilt)
            onNodeWithText("角度（度）　左と上が正").performTextReplacement("abc")
            waitForIdle()
            onNodeWithText("数字を入れてください").assertExists()
            onNodeWithText("角度（度）　左と上が正").performTextReplacement("5")
            onNodeWithText("この点を消す").performScrollTo().performClick()
            waitForIdle()
            assertNull(
                app.edit.state.value!!
                    .definition.tilt,
            )
        }

    @Test
    fun previewSendsNothing() =
        portrait {
            edit()
            gateway.requests.clear()
            onNodeWithText("動きを確認する").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("確認を始める").performScrollTo()
            mainClock.autoAdvance = false
            onNodeWithText("確認を始める").performClick()
            mainClock.advanceTimeBy(1700)
            onNodeWithText("一時停止").performClick()
            mainClock.autoAdvance = true
            waitForIdle()
            // 止めた時刻のまま残る
            val shown = onNodeWithText(" / 3.00秒", substring = true).fetchSemanticsNode()
            val seconds =
                shown.config[SemanticsProperties.Text]
                    .single()
                    .text
                    .substringBefore(' ')
                    .toDouble()
            assertTrue(seconds in 1.5..1.8, "$seconds")
            onNodeWithText("確認を始める").assertExists()
            save("preview")
            assertTrue(gateway.requests.isEmpty() && gateway.drives.isEmpty())
            app.back()
            waitForIdle()
            onNodeWithText("動きを確認する").assertExists()
        }

    @Test
    fun largeTextHidesNothingImportant() {
        for ((width, height) in listOf(360 to 740, 640 to 360)) {
            show(width, height, fontScale = 2f) {
                connect()
                app.openTab(RobotTab.ACTIONS)
                waitForIdle()
                play()
                checkWhole(onNodeWithText("止める"), "stop at $width x $height")
                if (width == 360) save("actions-playing-large-text")
                gateway.status.value = status()
                edit()
                app.edit.setDuration(2000.0, typed = false)
                waitForIdle()
                val reason = "走行の3番目の点：長さより後ろにあります。長さを延ばすか、点を動かしてください"
                checkWhole(onNodeWithText(reason), "reason at $width x $height")
                checkStopWorks("editor at $width x $height")
                if (width == 360) save("edit-invalid-large-text")
            }
        }
    }

    @Test
    fun anotherDeviceCannotBeStoppedNormally() =
        portrait {
            gateway.status.value = status(mode = Mode.ACTION, controller = Controller.OTHER)
            waitForIdle()
            onNodeWithText("ほかの端末がアクションを再生しています").assertIsDisplayed()
            onNodeWithText("止める").assertDoesNotExist()
            checkStopWorks("another device")
        }
}

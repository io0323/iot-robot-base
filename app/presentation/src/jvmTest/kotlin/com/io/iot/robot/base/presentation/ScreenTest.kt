package com.io.iot.robot.base.presentation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import com.io.iot.robot.base.domain.drive.DriveCommand
import com.io.iot.robot.base.domain.pairing.DiscoveredRobot
import com.io.iot.robot.base.domain.robot.BatteryLevel
import com.io.iot.robot.base.domain.robot.CliffPosition
import com.io.iot.robot.base.domain.robot.ConnectionError
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.RobotStatus
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.domain.robot.robotFailure
import com.io.iot.robot.base.presentation.app.AppViewModel
import com.io.iot.robot.base.presentation.app.RobotApp
import com.io.iot.robot.base.presentation.common.DeviceEffects
import com.io.iot.robot.base.presentation.common.RobotTab
import com.io.iot.robot.base.presentation.common.StopAction
import com.io.iot.robot.base.presentation.common.text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
internal class ScreenTest : UiTest() {
    @Test
    fun everyReasonHasItsTextAndButton() =
        show {
            connect()
            for (reason in StopReason.entries) {
                val release = reason.text.action == StopAction.RELEASE
                gateway.status.value =
                    status(safety = if (release) SafetyState.E_STOP else SafetyState.SAFE_STOP, reasons = setOf(reason))
                waitForIdle()
                onNodeWithText(text(reason.text.title)).assertIsDisplayed()
                onNodeWithText(text(reason.text.guide)).assertExists()
                assertEquals(release, onAllNodesWithText("解除する").fetchSemanticsNodes().isNotEmpty(), "$reason")
                val acknowledge = reason.text.action == StopAction.ACKNOWLEDGE
                assertEquals(acknowledge, onAllNodesWithText("確認しました").fetchSemanticsNodes().isNotEmpty(), "$reason")
                checkStopWorks("$reason")
            }
        }

    @Test
    fun reasonsMatchTheProtocol() {
        val schema = File("../../protocol/schemas/ws.schema.json").readText()
        val ipc = File("../../protocol/schemas/ipc.schema.json").readText()
        val known = StopReason.entries.map { it.name } - StopReason.UNKNOWN.name
        val pattern = Regex(""""COMM_LOST"[^]]*""")
        val listed =
            (pattern.find(schema) ?: pattern.find(ipc) ?: pattern.find(allSchemas()))!!
                .value
                .let { Regex("[A-Z_]+").findAll(it).map { match -> match.value }.toSet() }
        assertEquals(listed, known.toSet())
    }

    private fun allSchemas() =
        File("../../protocol/schemas").walk().filter { it.extension == "json" }.joinToString { it.readText() }

    @Test
    fun everyErrorHasItsText() {
        val texts =
            RobotError.entries.map { text(it.text) } + ConnectionError.entries.map { text(it.text) } +
                Mode.entries.map { text(it.text) } + SafetyState.entries.map { text(it.text) }
        assertTrue(texts.all { it.isNotBlank() })
    }

    @Test
    fun emergencyStopReasonsComeFirst() =
        show(height = 600) {
            connect(
                status(
                    safety = SafetyState.E_STOP,
                    reasons = setOf(StopReason.COMM_LOST, StopReason.LOW_BATTERY, StopReason.APP_ESTOP),
                ),
            )
            val stop = bounds(onNodeWithText(text(StopReason.APP_ESTOP.text.title)))
            val lost = bounds(onNodeWithText(text(StopReason.COMM_LOST.text.title)))
            val battery = bounds(onNodeWithText(text(StopReason.LOW_BATTERY.text.title)))
            assertTrue(stop.bottom <= lost.top && stop.bottom <= battery.top)
            onNodeWithText("解除する").performClick()
            waitForIdle()
            assertEquals(1, gateway.requests.count { it is RobotRequest.ReleaseEmergencyStop })
            assertEquals(0, gateway.requests.count { it is RobotRequest.AcknowledgeStop })
            save("drive-multiple-reasons")
        }

    @Test
    fun stopWorksOnEveryScreenAndInEveryState() {
        val places = mutableSetOf<Rect>()
        show {
            connect(status = null)
            places += checkStopWorks("connecting")
            for (state in listOf(
                ConnectionState.Reconnecting(3),
                ConnectionState.Failed(ConnectionError.UNAUTHORIZED),
                ConnectionState.Connected(null),
            )) {
                gateway.connection.value = state
                places += checkStopWorks("$state")
            }
            for (mode in Mode.entries) {
                for (safety in SafetyState.entries) {
                    gateway.status.value = status(mode, safety, controller = Controller.OTHER)
                    places += checkStopWorks("$mode $safety")
                }
            }
            // ほかの要求の応答を待っている間
            gateway.status.value = status(safety = SafetyState.SAFE_STOP, reasons = setOf(StopReason.CLIFF))
            gateway.answer = { if (it is RobotRequest.EmergencyStop) Result.success(Unit) else awaitCancellation() }
            waitForIdle()
            onNodeWithText("確認しました").performClick()
            waitForIdle()
            onNodeWithText("確認しました").assertIsNotEnabled()
            places += checkStopWorks("waiting")
            app.openSettings()
            places += checkStopWorks("settings")
        }
        assertEquals(1, places.size, "$places")
    }

    @Test
    fun notConnectedMeansNoStopButton() =
        show(width = 360, height = 740) {
            onNodeWithContentDescription(STOP).assertDoesNotExist()
            stores.discovered.value = Result.success(listOf(DiscoveredRobot("ミマワリ 居間", "192.168.0.7", 8080)))
            save("connect")
        }

    @Test
    fun missingValuesAreShownAsADash() =
        show {
            connect(
                status(
                    mode = Mode.UNKNOWN,
                    safety = SafetyState.UNKNOWN,
                ).copy(batteryVolts = null, batteryLevel = BatteryLevel.UNKNOWN),
            )
            gateway.connection.value = ConnectionState.Connected(null)
            waitForIdle()
            onNodeWithText("電池 — V").assertIsDisplayed()
            onNodeWithText("遅延 — ms").assertIsDisplayed()
            onNodeWithText("本体の応答なし").assertIsDisplayed()
            onNodeWithText("安全状態が分かりません").assertIsDisplayed()
            onNodeWithText("操縦を始める").assertIsNotEnabled()
            save("drive-unknown")
        }

    @Test
    fun anUndeliveredStopIsExplained() =
        show {
            connect()
            gateway.answer = { robotFailure(RobotError.NOT_CONNECTED) }
            gateway.connection.value = ConnectionState.Reconnecting(2)
            stopButton().performClick()
            waitUntil(timeoutMillis = 3000) {
                onAllNodesWithText("届いていません。本体のボタンを押してください").fetchSemanticsNodes().isNotEmpty()
            }
            stopButton().assertIsDisplayed()
            save("drive-disconnected")
        }

    @Test
    fun anEmptyBatteryIsNotShownAsALostConnection() =
        show {
            connect()
            val guide = "電池が少ないため、本体の電源を切ります。電池を充電してください"
            for (state in listOf(
                ConnectionState.Connected(20, poweringOff = true),
                ConnectionState.Reconnecting(3, poweredOff = true),
            )) {
                gateway.connection.value = state
                for (tab in listOf(RobotTab.PATROL, RobotTab.ACTIONS, RobotTab.DRIVE)) {
                    app.openTab(tab)
                    waitForIdle()
                    onNodeWithText(guide, substring = true).assertExists()
                    onNodeWithText("主電源のスイッチも切ってください", substring = true).assertExists()
                    onNodeWithText("接続が切れました", substring = true).assertDoesNotExist()
                }
            }
            save("drive-power-off")
            gateway.connection.value = ConnectionState.Reconnecting(1)
            waitForIdle()
            onNodeWithText("接続が切れました", substring = true).assertExists()
            onNodeWithText(guide, substring = true).assertDoesNotExist()
        }

    @Test
    fun stopIsSentOnTouchWhileTheStickIsHeld() =
        show {
            connect()
            onNodeWithText("操縦を始める").performClick()
            waitForIdle()
            val stick = bounds(onNodeWithContentDescription("走行のスティック")).center
            val stop = bounds(stopButton()).center
            onRoot().performTouchInput {
                down(0, stick)
                moveTo(0, stick.copy(y = stick.y - 100f))
            }
            waitUntil(timeoutMillis = 3000) { gateway.drives.any { it.linearMps > 0 } }
            onRoot().performTouchInput { down(1, stop) }
            waitForIdle()
            // 指を離す前に送り、倒したままのスティックにも従わない
            assertEquals(1, gateway.requests.count { it is RobotRequest.EmergencyStop })
            assertEquals(DriveCommand.ZERO, gateway.drives.last())
            val sent = gateway.drives.size
            onRoot().performTouchInput {
                moveTo(1, stop.copy(x = stop.x - 300f))
                moveTo(0, stick.copy(y = stick.y - 50f))
                up(1)
            }
            waitForIdle()
            assertEquals(sent, gateway.drives.size)
            assertEquals(1, gateway.requests.count { it is RobotRequest.EmergencyStop })
            onRoot().performTouchInput { up(0) }
        }

    @Test
    fun anUndeliveredStopDoesNotCoverTheReason() =
        show(width = 800, fontScale = 2f) {
            connect(status(safety = SafetyState.SAFE_STOP, reasons = setOf(StopReason.CLIFF)))
            gateway.answer = { robotFailure(RobotError.NOT_CONNECTED) }
            stopButton().performClick()
            val message = "届いていません。本体のボタンを押してください"
            waitUntil(timeoutMillis = 3000) { onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
            val notice = bounds(onNodeWithText(message).assertIsDisplayed())
            val title = onNodeWithText(text(StopReason.CLIFF.text.title)).assertIsDisplayed()
            assertEquals(
                title
                    .fetchSemanticsNode()
                    .size.height
                    .toFloat(),
                bounds(title).height,
                1f,
            )
            assertTrue(!notice.overlaps(bounds(title)) && !notice.overlaps(bounds(stopButton())))
        }

    @Test
    fun noFloorIsShownOnlyWhenBothEndsAreMissing() =
        show(width = 800) {
            val front = setOf(CliffPosition.FRONT_LEFT, CliffPosition.FRONT_RIGHT)
            val rear = setOf(CliffPosition.REAR_RIGHT)
            val stopped = status(safety = SafetyState.SAFE_STOP, reasons = setOf(StopReason.CLIFF))
            connect(stopped)
            // 位置が空なのは、前の版の本体
            for ((cliffs, title) in listOf(
                emptySet<CliffPosition>() to "段差を見つけて止まりました",
                front to "段差を見つけて止まりました",
                rear to "段差を見つけて止まりました",
                front + rear to "床を検出できません",
            )) {
                gateway.status.value = stopped.copy(cliffs = cliffs)
                waitForIdle()
                onNodeWithText(title).assertIsDisplayed()
                onNodeWithText("確認しました").assertExists()
            }
            // 段差が理由でなければ、位置があっても別の理由を出す
            gateway.status.value = stopped.copy(reasons = setOf(StopReason.TILT), cliffs = front + rear)
            waitForIdle()
            onNodeWithText("床を検出できません").assertDoesNotExist()
        }

    @Test
    fun largeTextHidesNeitherTheStopButtonNorTheReason() {
        // 幅320は、iPad の画面を分割したときのいちばん狭い形
        for ((width, height) in listOf(640 to 360, 800 to 360, 320 to 1000)) {
            for (reason in StopReason.entries) {
                show(width, height, fontScale = 2f) {
                    val release = reason.text.action == StopAction.RELEASE
                    connect(
                        status(
                            safety = if (release) SafetyState.E_STOP else SafetyState.SAFE_STOP,
                            reasons = setOf(reason),
                        ),
                    )
                    val stop = checkStopWorks("$reason at 200%")
                    val title = onNodeWithText(text(reason.text.title)).assertIsDisplayed()
                    val visible = bounds(title)
                    val whole = title.fetchSemanticsNode().size
                    assertEquals(whole.height.toFloat(), visible.height, 1f, "$reason is cut off at $width x $height")
                    assertTrue(!visible.overlaps(stop), "$reason is under the stop button")
                    for (stick in listOf("走行のスティック", "首のスティック")) {
                        val node = onNodeWithContentDescription(stick).assertIsDisplayed()
                        assertTrue(!bounds(node).overlaps(visible) && !bounds(node).overlaps(stop), "$stick at $width")
                    }
                    if (reason == StopReason.CLIFF && width == 800) save("drive-large-text")
                    if (reason == StopReason.CLIFF && width == 320) save("drive-narrow-large-text")
                    if (reason.text.action == StopAction.ACKNOWLEDGE) {
                        onNodeWithText("確認しました").performScrollTo().assertIsDisplayed()
                    }
                }
            }
        }
        show(width = 360, height = 740, fontScale = 2f) {
            connect()
            app.openSettings()
            checkStopWorks("settings at 200%")
            save("settings-large-text")
        }
    }

    @Test
    fun picturesOfTheOtherStates() {
        show(width = 800) {
            connect(status(mode = Mode.MANUAL, controller = Controller.SELF))
            save("drive")
            gateway.status.value = status(safety = SafetyState.SAFE_STOP, reasons = setOf(StopReason.CLIFF))
            waitForIdle()
            save("drive-stopped")
        }
        show(width = 360, height = 740) {
            app.openPairing()
            waitForIdle()
            save("pairing")
            app.openSettings()
            waitForIdle()
            save("settings")
        }
    }
}

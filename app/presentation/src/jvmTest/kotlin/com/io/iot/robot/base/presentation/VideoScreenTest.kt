package com.io.iot.robot.base.presentation

import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.domain.robot.VideoFrame
import com.io.iot.robot.base.presentation.common.StopAction
import com.io.iot.robot.base.presentation.common.text
import java.awt.Color
import java.awt.GradientPaint
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val VIDEO = "ロボットのカメラの映像"
private const val MISSING = "映像がありません"
private const val STOPPED = "映像が止まっています"

/** 白い壁と床。文字が読みにくい、明るい映像にする。 */
private val picture: ByteArray =
    ByteArrayOutputStream().use { out ->
        val image = BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            paint = GradientPaint(0f, 0f, Color(0xFFFFFF), 0f, 480f, Color(0xD8C8A8))
            fillRect(0, 0, 640, 480)
            color = Color(0x4060A0)
            fillRect(250, 160, 140, 140)
            dispose()
        }
        ImageIO.write(image, "jpg", out)
        out.toByteArray()
    }

@OptIn(ExperimentalTestApi::class)
internal class VideoScreenTest : UiTest() {
    private var sequence = 0L

    private fun DesktopComposeUiTest.showPicture() {
        sequence++
        gateway.frames.tryEmit(VideoFrame(sequence, sequence, picture))
        waitUntil(timeoutMillis = 5000) {
            app.video.state.value
                .run { image != null && !stopped }
        }
        waitForIdle()
    }

    private fun DesktopComposeUiTest.waitForStopped() =
        waitUntil(timeoutMillis = 5000) { onAllNodesWithText(STOPPED).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun drivingStartsWithoutTheVideo() =
        show {
            connect()
            onNodeWithText(MISSING).assertIsDisplayed()
            onNodeWithText("操縦を始める").assertIsDisplayed().assertIsEnabled().performClick()
            waitForIdle()
            assertEquals(Mode.MANUAL, gateway.status.value?.mode)
            save("video-missing")
        }

    @Test
    fun theStickAndStopWorkOverTheVideo() =
        show(width = 800) {
            connect()
            showPicture()
            onNodeWithContentDescription(VIDEO).assertIsDisplayed()
            onNodeWithText(MISSING).assertDoesNotExist()
            onNodeWithText("操縦を始める").performClick()
            waitForIdle()
            val stick = bounds(onNodeWithContentDescription("走行のスティック").assertIsDisplayed()).center
            onRoot().performTouchInput {
                down(0, stick)
                moveTo(0, stick.copy(y = stick.y - 100f))
            }
            waitUntil(timeoutMillis = 3000) { gateway.drives.any { it.linearMps > 0 } }
            onRoot().performTouchInput { up(0) }
            waitForIdle()
            showPicture()
            save("video")
            waitForStopped()
            onNodeWithText(STOPPED).assertIsDisplayed()
            // 止まっても、操縦は続く
            assertEquals(Mode.MANUAL, gateway.status.value?.mode)
            save("video-stopped")
            showPicture()
            onNodeWithText(STOPPED).assertDoesNotExist()
            checkStopWorks("over the video")
        }

    @Test
    fun theReasonStaysReadableOverTheVideo() {
        for ((width, height) in listOf(640 to 360, 800 to 360)) {
            for (reason in StopReason.entries) {
                show(width, height, fontScale = 2f) {
                    val release = reason.text.action == StopAction.RELEASE
                    connect(
                        status(
                            safety = if (release) SafetyState.E_STOP else SafetyState.SAFE_STOP,
                            reasons = setOf(reason),
                        ),
                    )
                    showPicture()
                    val stop = checkStopWorks("$reason over the video")
                    val title = onNodeWithText(text(reason.text.title)).assertIsDisplayed()
                    val whole = title.fetchSemanticsNode().size
                    assertEquals(whole.height.toFloat(), bounds(title).height, 1f, "$reason at $width x $height")
                    assertTrue(!bounds(title).overlaps(stop), "$reason is under the stop button")
                    if (reason == StopReason.CLIFF && width == 800) {
                        showPicture()
                        save("video-large-text")
                    }
                }
            }
        }
        show(width = 800) {
            connect(status(safety = SafetyState.SAFE_STOP, reasons = setOf(StopReason.CLIFF)))
            showPicture()
            save("video-safe-stop")
            gateway.status.value = status(mode = Mode.PATROL, controller = Controller.OTHER)
            waitForIdle()
            onNodeWithContentDescription(VIDEO).assertIsDisplayed()
        }
    }
}

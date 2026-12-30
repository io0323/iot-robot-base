package com.io.iot.robot.base.presentation

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.RobotConstants.Video
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.VideoFrame
import com.io.iot.robot.base.presentation.common.RobotTab
import com.io.iot.robot.base.presentation.drive.VideoUiState
import com.io.iot.robot.base.presentation.drive.VideoViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** iOS では、画面を作る前に本物の画像を作れない。ここでは、同じ画像かどうかだけを見る。 */
private class TestImage : ImageBitmap {
    override val width = 1
    override val height = 1
    override val colorSpace = ColorSpaces.Srgb
    override val hasAlpha = false
    override val config = ImageBitmapConfig.Argb8888

    override fun readPixels(
        buffer: IntArray,
        startX: Int,
        startY: Int,
        width: Int,
        height: Int,
        bufferOffset: Int,
        stride: Int,
    ) = error("描かない")

    override fun prepareToDraw() = Unit
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class VideoViewModelTest {
    private val gateway = FakeGateway()
    private val decoded = mutableListOf<Int>()

    private fun TestScope.video() =
        VideoViewModel(gateway, StandardTestDispatcher(testScheduler)) { jpeg ->
            decoded += jpeg.single().toInt()
            require(jpeg.single() >= 0) { "壊れた画像" }
            TestImage()
        }

    private fun TestScope.give(
        sequence: Long,
        capturedAtMs: Long = sequence,
        content: Int = sequence.toInt(),
    ) {
        gateway.frames.tryEmit(VideoFrame(sequence, capturedAtMs, byteArrayOf(content.toByte())))
        runCurrent()
    }

    @Test
    fun aStoppedPictureIsMarkedUntilTheNextOne() =
        runTest {
            val video = video()
            backgroundScope.launch { video.watch() }
            runCurrent()
            assertEquals(VideoUiState(), video.state.value)
            give(1)
            val first = assertNotNull(video.state.value.image)
            advanceTimeBy(Video.STALE_AFTER_MS - 1L)
            runCurrent()
            assertFalse(video.state.value.stopped)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(video.state.value.stopped)
            // 新しい1枚が届くまで、暗いまま残す
            advanceTimeBy(60_000)
            assertSame(first, video.state.value.image)
            give(2)
            assertFalse(video.state.value.stopped)
        }

    @Test
    fun theSamePictureOrABrokenOneIsNotNews() =
        runTest {
            val video = video()
            backgroundScope.launch { video.watch() }
            runCurrent()
            give(5)
            advanceTimeBy(900)
            give(5)
            give(6, content = -1)
            advanceTimeBy(100)
            runCurrent()
            assertTrue(video.state.value.stopped)
            // 本体が起動し直した後の小さい連番は、新しい映像
            give(1, capturedAtMs = 99)
            assertFalse(video.state.value.stopped)
            assertEquals(listOf(5, -1, 1), decoded)
        }

    @Test
    fun picturesAreThrownAwayAtTheEnd() =
        runTest {
            val video = video()
            val watching = backgroundScope.launch { video.watch() }
            runCurrent()
            give(1)
            watching.cancel()
            runCurrent()
            assertEquals(VideoUiState(), video.state.value)
        }

    @Test
    fun onlyTheDriveScreenInFrontReceives() =
        runTest {
            val app = appViewModel(backgroundScope, gateway)
            app.connect.open(robot)
            gateway.connection.value = ConnectionState.Connected(20)
            gateway.status.value = status()
            runCurrent()
            assertEquals(0, gateway.watching, "前面に出る前")
            app.onForeground()
            runCurrent()
            assertEquals(1, gateway.watching)

            for (tab in RobotTab.entries.filter { it != RobotTab.DRIVE }) {
                app.openTab(tab)
                runCurrent()
                assertEquals(0, gateway.watching, "$tab")
                app.openTab(RobotTab.DRIVE)
                runCurrent()
                assertEquals(1, gateway.watching)
            }
            app.openSettings()
            runCurrent()
            assertEquals(0, gateway.watching)
            app.back()
            runCurrent()
            assertEquals(1, gateway.watching)

            app.onBackground()
            runCurrent()
            assertEquals(0, gateway.watching)
            assertNull(
                app.video.state.value.image,
            )
            gateway.requests.clear()
            app.onForeground()
            runCurrent()
            assertEquals(1, gateway.watching)
            // 映像が戻っても、操縦は始まらない
            assertTrue(gateway.requests.none { it is RobotRequest.StartMode })

            app.back()
            runCurrent()
            assertEquals(0, gateway.watching, "切断した後")
        }
}

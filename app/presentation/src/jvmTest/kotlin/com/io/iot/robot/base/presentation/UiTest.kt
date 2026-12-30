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
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.RobotStatus
import com.io.iot.robot.base.presentation.app.AppViewModel
import com.io.iot.robot.base.presentation.app.RobotApp
import com.io.iot.robot.base.presentation.common.DeviceEffects
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertTrue

internal const val STOP = "緊急停止"

/** 画面の試験で使う、共通の道具。 */
@OptIn(ExperimentalTestApi::class)
internal abstract class UiTest {
    protected val gateway = FakeGateway()
    protected val stores = FakeStores()
    protected val actions = FakeActions()
    protected val routes = FakeRoutes()
    protected val history = FakeHistory()
    protected lateinit var app: AppViewModel

    /** 小さめの端末の大きさ（dp）で画面を出す。 */
    protected fun show(
        width: Int = 640,
        height: Int = 360,
        fontScale: Float = 1f,
        test: DesktopComposeUiTest.() -> Unit,
    ) = runDesktopComposeUiTest(width * SCALE, height * SCALE) {
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        app = appViewModel(scope, gateway, stores, actions, routes, history)
        app.onForeground()
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(SCALE.toFloat(), fontScale)) {
                RobotApp(app, DeviceEffects.None, fakeInputs)
            }
        }
        try {
            test()
        } finally {
            scope.cancel()
        }
    }

    protected fun DesktopComposeUiTest.connect(status: RobotStatus? = status()) {
        app.connect.open(robot)
        if (status != null) {
            gateway.connection.value = ConnectionState.Connected(24)
            gateway.status.value = status
        }
        waitForIdle()
    }

    protected fun DesktopComposeUiTest.stopButton() = onNodeWithContentDescription(STOP)

    /** 押せて、押したらすぐ送られる。 */
    protected fun DesktopComposeUiTest.checkStopWorks(where: String): Rect {
        gateway.requests.clear()
        stopButton()
            .assertIsDisplayed()
            .assertIsEnabled()
            .assertHasClickAction()
            .performClick()
        waitForIdle()
        assertTrue(gateway.requests.any { it is RobotRequest.EmergencyStop }, where)
        app.emergencyStop.cancel()
        return stopButton().fetchSemanticsNode().boundsInRoot
    }

    protected fun DesktopComposeUiTest.save(name: String) {
        val folder = File("build/screenshots").apply { mkdirs() }
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(folder, "$name.png"))
    }

    protected fun text(resource: org.jetbrains.compose.resources.StringResource) = runBlocking { getString(resource) }

    protected fun bounds(node: SemanticsNodeInteraction) = node.fetchSemanticsNode().boundsInRoot

    protected companion object {
        const val SCALE = 2
    }
}

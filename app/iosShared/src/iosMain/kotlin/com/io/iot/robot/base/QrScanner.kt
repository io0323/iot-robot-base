package com.io.iot.robot.base

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.UIKitView
import com.io.iot.robot.base.shared.resources.*
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readValue
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.compose.resources.stringResource
import platform.AVFoundation.AVAuthorizationStatusAuthorized
import platform.AVFoundation.AVCaptureConnection
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureDeviceInput
import platform.AVFoundation.AVCaptureMetadataOutput
import platform.AVFoundation.AVCaptureMetadataOutputObjectsDelegateProtocol
import platform.AVFoundation.AVCaptureOutput
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureSessionInterruptionReasonKey
import platform.AVFoundation.AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableInBackground
import platform.AVFoundation.AVCaptureSessionRuntimeErrorNotification
import platform.AVFoundation.AVCaptureSessionWasInterruptedNotification
import platform.AVFoundation.AVCaptureVideoPreviewLayer
import platform.AVFoundation.AVLayerVideoGravityResizeAspectFill
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVMetadataMachineReadableCodeObject
import platform.AVFoundation.AVMetadataObjectTypeQRCode
import platform.AVFoundation.authorizationStatusForMediaType
import platform.AVFoundation.requestAccessForMediaType
import platform.CoreGraphics.CGRectZero
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIView
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_queue_create
import kotlin.coroutines.resume

private enum class Scan { WAITING, DENIED, SCANNING, FAILED }

/** カメラの許可は、読み取りを始めるときにだけ求める。 */
@Composable
internal fun QrScanner(onText: (String) -> Unit) {
    var scan by remember { mutableStateOf(Scan.WAITING) }
    val scope = rememberCoroutineScope()
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when (scan) {
            Scan.SCANNING -> {
                Text(stringResource(Res.string.scan_preview))
                CameraPreview(onText, onFailed = { scan = Scan.FAILED })
                return@Column
            }

            Scan.DENIED -> {
                Text(stringResource(Res.string.scan_denied))
                Button(onClick = ::openSettings) { Text(stringResource(Res.string.open_settings)) }
            }

            Scan.FAILED -> {
                Text(stringResource(Res.string.scan_failed))
            }

            Scan.WAITING -> {}
        }
        Button(onClick = { scope.launch { scan = if (requestCamera()) Scan.SCANNING else Scan.DENIED } }) {
            Text(stringResource(Res.string.scan_start))
        }
    }
}

/** 一度答えた後は、OS は尋ねずに、前の答えを返す。 */
private suspend fun requestCamera(): Boolean =
    AVCaptureDevice.authorizationStatusForMediaType(AVMediaTypeVideo) == AVAuthorizationStatusAuthorized ||
        suspendCancellableCoroutine { continuation ->
            AVCaptureDevice.requestAccessForMediaType(AVMediaTypeVideo) { granted ->
                dispatch_async(dispatch_get_main_queue()) { if (continuation.isActive) continuation.resume(granted) }
            }
        }

@OptIn(ExperimentalForeignApi::class)
@Composable
private fun CameraPreview(
    onText: (String) -> Unit,
    onFailed: () -> Unit,
) {
    val currentOnText by rememberUpdatedState(onText)
    val currentOnFailed by rememberUpdatedState(onFailed)
    val camera = remember { QrCamera(onText = { currentOnText(it) }, onFailed = { currentOnFailed() }) }
    DisposableEffect(camera) {
        camera.start()
        onDispose { camera.stop() }
    }
    UIKitView(
        factory = { PreviewView(camera.session) },
        modifier = Modifier.fillMaxWidth().aspectRatio(1f).clipToBounds(),
    )
}

@OptIn(ExperimentalForeignApi::class)
private class PreviewView(
    session: AVCaptureSession,
) : UIView(frame = CGRectZero.readValue()) {
    private val preview =
        AVCaptureVideoPreviewLayer(session = session).apply { videoGravity = AVLayerVideoGravityResizeAspectFill }

    init {
        layer.addSublayer(preview)
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        preview.frame = bounds
    }
}

/** 端末の中だけで読み取る。画像は保存しない。 */
@OptIn(ExperimentalForeignApi::class)
private class QrCamera(
    private val onText: (String) -> Unit,
    private val onFailed: () -> Unit,
) : NSObject(),
    AVCaptureMetadataOutputObjectsDelegateProtocol {
    val session = AVCaptureSession()

    // 開始と停止は時間がかかるので、画面のスレッドでは行わない。順番は守る
    private val queue = dispatch_queue_create("robot-base.camera", null)
    private var observers = emptyList<Any>()

    fun start() {
        // カメラがない、ほかのアプリが使っているなど。使えないことだけを伝える
        if (!prepare()) {
            onFailed()
            return
        }
        observers =
            listOf(
                observe(AVCaptureSessionRuntimeErrorNotification) { onFailed() },
                observe(AVCaptureSessionWasInterruptedNotification) { reason ->
                    // 背面にいる間だけの中断は、前面に戻ると OS が再開する
                    if (reason != AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableInBackground) onFailed()
                },
            )
        dispatch_async(queue) { session.startRunning() }
    }

    private fun prepare(): Boolean {
        val device = AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeVideo) ?: return false
        val input = AVCaptureDeviceInput.deviceInputWithDevice(device, error = null) ?: return false
        val output = AVCaptureMetadataOutput()
        if (!session.canAddInput(input) || !session.canAddOutput(output)) {
            return false
        }
        session.addInput(input)
        session.addOutput(output)
        if (AVMetadataObjectTypeQRCode !in output.availableMetadataObjectTypes) {
            return false
        }
        output.metadataObjectTypes = listOf(AVMetadataObjectTypeQRCode)
        output.setMetadataObjectsDelegate(this, dispatch_get_main_queue())
        return true
    }

    private fun observe(
        name: String?,
        onEvent: (reason: Long?) -> Unit,
    ): Any =
        NSNotificationCenter.defaultCenter.addObserverForName(name, session, NSOperationQueue.mainQueue) { event ->
            onEvent((event?.userInfo?.get(AVCaptureSessionInterruptionReasonKey) as? NSNumber)?.longValue)
        }

    fun stop() {
        observers.forEach(NSNotificationCenter.defaultCenter::removeObserver)
        observers = emptyList()
        dispatch_async(queue) { session.stopRunning() }
    }

    override fun captureOutput(
        output: AVCaptureOutput,
        didOutputMetadataObjects: List<*>,
        fromConnection: AVCaptureConnection,
    ) {
        val code = didOutputMetadataObjects.firstOrNull() as? AVMetadataMachineReadableCodeObject
        code?.stringValue?.let(onText)
    }
}

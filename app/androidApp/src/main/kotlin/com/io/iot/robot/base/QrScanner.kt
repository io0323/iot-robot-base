package com.io.iot.robot.base

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import java.util.concurrent.Executors

private enum class Scan { WAITING, DENIED, SCANNING, FAILED }

/** カメラの許可は、読み取りを始めるときにだけ求める。 */
@Composable
internal fun QrScanner(
    activity: ComponentActivity,
    onText: (String) -> Unit,
) {
    var scan by remember { mutableStateOf(Scan.WAITING) }
    val request =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            scan = if (granted) Scan.SCANNING else Scan.DENIED
        }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when (scan) {
            Scan.SCANNING -> {
                Text(stringResource(R.string.scan_preview))
                CameraPreview(activity, onText, onFailed = { scan = Scan.FAILED })
                return@Column
            }

            Scan.DENIED -> {
                Text(stringResource(R.string.scan_denied))
                Button(onClick = activity::openAppSettings) { Text(stringResource(R.string.open_settings)) }
            }

            Scan.FAILED -> {
                Text(stringResource(R.string.scan_failed))
            }

            Scan.WAITING -> {}
        }
        Button(
            onClick = {
                val granted =
                    activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                if (granted) scan = Scan.SCANNING else request.launch(Manifest.permission.CAMERA)
            },
        ) { Text(stringResource(R.string.scan_start)) }
    }
}

@Composable
private fun CameraPreview(
    activity: ComponentActivity,
    onText: (String) -> Unit,
    onFailed: () -> Unit,
) {
    val view = remember { PreviewView(activity) }
    val currentOnText by rememberUpdatedState(onText)
    LaunchedEffect(view) {
        val executor = Executors.newSingleThreadExecutor()
        val preview = Preview.Builder().build().apply { surfaceProvider = view.surfaceProvider }
        val analysis = ImageAnalysis.Builder().build()
        val reader = QrReader()
        analysis.setAnalyzer(executor) { image ->
            image.use(reader::read)?.let { text -> activity.runOnUiThread { currentOnText(text) } }
        }
        try {
            val cameras = ProcessCameraProvider.awaitInstance(activity)
            try {
                cameras.bindToLifecycle(activity, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                awaitCancellation()
            } finally {
                cameras.unbind(preview, analysis)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // カメラがない、ほかのアプリが使っているなど。理由は端末ごとに違うので、使えないことだけを伝える
            onFailed()
        } finally {
            analysis.clearAnalyzer()
            executor.shutdown()
        }
    }
    AndroidView({ view }, Modifier.fillMaxWidth().aspectRatio(1f).clipToBounds())
}

private class QrReader {
    private val reader =
        MultiFormatReader().apply {
            setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
        }

    /** 明るさの面だけを使う。QR コードは向きを問わず読めるので、画像を回さない。 */
    fun read(image: ImageProxy): String? {
        val plane = image.planes[0]
        val bytes = ByteArray(plane.buffer.remaining()).also(plane.buffer::get)
        val rows = minOf(image.height, bytes.size / plane.rowStride)
        val source =
            PlanarYUVLuminanceSource(bytes, plane.rowStride, rows, 0, 0, image.width, rows, false)
        return try {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
        } catch (_: NotFoundException) {
            null
        } finally {
            reader.reset()
        }
    }
}

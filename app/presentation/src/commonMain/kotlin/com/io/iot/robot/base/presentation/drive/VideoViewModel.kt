package com.io.iot.robot.base.presentation.drive

import androidx.compose.ui.graphics.ImageBitmap
import com.io.iot.robot.base.domain.robot.RobotConstants.Video
import com.io.iot.robot.base.domain.robot.RobotGateway
import com.io.iot.robot.base.domain.robot.VideoFrame
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.decodeToImageBitmap

data class VideoUiState(
    /** 最後に届いた画像。1枚も届いていなければ null。 */
    val image: ImageBitmap? = null,
    /** image は、今の様子ではない。 */
    val stopped: Boolean = false,
)

/** 操縦の画面の映像。画像はメモリーの中だけに置く。 */
class VideoViewModel(
    private val gateway: RobotGateway,
    private val decoding: CoroutineDispatcher = Dispatchers.Default,
    private val decode: (ByteArray) -> ImageBitmap = { it.decodeToImageBitmap() },
) {
    private val _state = MutableStateFlow(VideoUiState())
    val state: StateFlow<VideoUiState> = _state.asStateFlow()

    /** 取り消されるまで受け取る。終わったら画像を捨てる。 */
    internal suspend fun watch() {
        val shown = MutableStateFlow<VideoFrame?>(null)
        try {
            coroutineScope {
                launch {
                    shown.collectLatest { frame ->
                        if (frame != null) {
                            delay(Video.STALE_AFTER_MS.toLong())
                            // つなぎ直しても、次の1枚が届くまではこのまま残す
                            _state.update { it.copy(stopped = true) }
                        }
                    }
                }
                // 復号の間に届いた分は、最新の1枚だけを残す
                gateway.video.conflate().collect { frame ->
                    val last = shown.value
                    val same = last?.sequence == frame.sequence && last.capturedAtMs == frame.capturedAtMs
                    val image = if (same) null else decodeOrNull(frame.jpeg)
                    if (image != null) {
                        shown.value = frame
                        _state.value = VideoUiState(image)
                    }
                }
            }
        } finally {
            _state.value = VideoUiState()
        }
    }

    /** 画面のスレッドでは行わない。壊れていれば null にし、届かなかったのと同じに扱う。 */
    private suspend fun decodeOrNull(jpeg: ByteArray): ImageBitmap? =
        try {
            withContext(decoding) { decode(jpeg) }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
}

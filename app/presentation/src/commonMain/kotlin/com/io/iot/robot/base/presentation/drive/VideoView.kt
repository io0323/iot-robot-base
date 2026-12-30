package com.io.iot.robot.base.presentation.drive

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/** 止まった画像を、今の映像と見間違えないようにする暗さ。 */
private val STOPPED_FILTER = ColorFilter.tint(Color(0xFF606060), BlendMode.Multiply)

private const val PANEL_ALPHA = 0.85f

/**
 * 切り取らずに、全体を見せる。端に写った物を見落とさせないため。
 *
 * 画像は描く段階でだけ読む。1枚ごとに画面を組み直すと、同じスレッドで送る操縦の指令が遅れる。
 */
@Composable
internal fun VideoImage(
    state: State<VideoUiState>,
    modifier: Modifier,
) {
    val exists by remember(state) { derivedStateOf { state.value.image != null } }
    if (!exists) return
    val description = stringResource(Res.string.video_description)
    Canvas(modifier.semantics { contentDescription = description }) {
        val (image, stopped) = state.value
        if (image == null) return@Canvas
        val scale = minOf(size.width / image.width, size.height / image.height)
        val shown = IntSize((image.width * scale).roundToInt(), (image.height * scale).roundToInt())
        drawImage(
            image = image,
            dstOffset =
                IntOffset(
                    ((size.width - shown.width) / 2).roundToInt(),
                    ((size.height - shown.height) / 2).roundToInt(),
                ),
            dstSize = shown,
            colorFilter = if (stopped) STOPPED_FILTER else null,
        )
    }
}

@Composable
internal fun VideoMessage(state: State<VideoUiState>) {
    val message by remember(state) {
        derivedStateOf {
            val video = state.value
            when {
                video.image == null -> Res.string.video_missing
                video.stopped -> Res.string.video_stopped
                else -> null
            }
        }
    }
    val shown = message ?: return
    OverVideo(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        Text(
            stringResource(shown),
            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            style = MaterialTheme.typography.titleSmall,
        )
    }
}

/** 映像の明るさに関係なく読めるように、下に敷く。 */
@Composable
internal fun OverVideo(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) = Surface(
    modifier,
    shape = RoundedCornerShape(8.dp),
    color = MaterialTheme.colorScheme.surface.copy(alpha = PANEL_ALPHA),
    contentColor = MaterialTheme.colorScheme.onSurface,
    content = content,
)

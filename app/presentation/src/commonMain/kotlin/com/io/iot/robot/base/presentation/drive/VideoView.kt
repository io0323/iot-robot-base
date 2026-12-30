package com.io.iot.robot.base.presentation.drive

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.stringResource

/** 止まった画像を、今の映像と見間違えないようにする暗さ。 */
private val STOPPED_FILTER = ColorFilter.tint(Color(0xFF606060), BlendMode.Multiply)

private const val PANEL_ALPHA = 0.85f

/** 切り取らずに、全体を見せる。端に写った物を見落とさせないため。 */
@Composable
internal fun VideoImage(
    state: VideoUiState,
    modifier: Modifier,
) {
    val image = state.image ?: return
    Image(
        bitmap = image,
        contentDescription = stringResource(Res.string.video_description),
        modifier = modifier,
        contentScale = ContentScale.Fit,
        colorFilter = if (state.stopped) STOPPED_FILTER else null,
    )
}

@Composable
internal fun VideoMessage(state: VideoUiState) {
    val message =
        when {
            state.image == null -> Res.string.video_missing
            state.stopped -> Res.string.video_stopped
            else -> return
        }
    OverVideo(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        Text(
            stringResource(message),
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

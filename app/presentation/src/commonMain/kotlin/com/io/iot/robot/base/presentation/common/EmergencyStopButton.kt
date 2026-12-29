package com.io.iot.robot.base.presentation.common

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.domain.safety.EmergencyStopState
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.stringResource

private val BUTTON_SIZE = 72.dp
private val MARGIN = 8.dp

/** 緊急停止ボタンのために、画面の右上に空けておく幅。 */
internal val STOP_BUTTON_AREA = BUTTON_SIZE + MARGIN * 2

private val STOP_RED = Color(0xFFC62828)

/** 緊急停止の送信の状況。ほかの案内を隠さないよう、重ねずに場所を取る。 */
@Composable
internal fun EmergencyStopNotice(state: EmergencyStopState) {
    val message =
        when (state) {
            EmergencyStopState.READY -> return
            EmergencyStopState.SENDING -> Res.string.stop_sending
            EmergencyStopState.NOT_DELIVERED -> Res.string.stop_not_delivered
        }
    Text(
        stringResource(message),
        color = Color.White,
        modifier =
            Modifier
                .padding(start = MARGIN, top = MARGIN, end = STOP_BUTTON_AREA)
                .fillMaxWidth()
                .background(STOP_RED, RoundedCornerShape(8.dp))
                .padding(8.dp)
                .semantics { liveRegion = LiveRegionMode.Assertive },
    )
}

/** どの状態でも押せる。無効にする引数を、あえて持たない。 */
@Composable
internal fun EmergencyStopButton(
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val description = stringResource(Res.string.stop_button_description)
    val currentOnStop by rememberUpdatedState(onStop)
    Box(
        modifier
            .padding(MARGIN)
            .size(BUTTON_SIZE)
            .clip(CircleShape)
            .background(STOP_RED)
            .pointerInput(Unit) {
                // 指を離すまで待つと、指がずれたときに送られない。触れた時点で送る
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false).consume()
                    currentOnStop()
                    waitForUpOrCancellation()
                }
            }.clearAndSetSemantics {
                contentDescription = description
                role = Role.Button
                onClick {
                    onStop()
                    true
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        // 文字の拡大で丸からはみ出さないよう、大きさを dp で決める
        val size = with(LocalDensity.current) { 24.dp.toSp() }
        Text(
            stringResource(Res.string.stop_button),
            color = Color.White,
            fontSize = size,
            fontWeight = FontWeight.Bold,
        )
    }
}

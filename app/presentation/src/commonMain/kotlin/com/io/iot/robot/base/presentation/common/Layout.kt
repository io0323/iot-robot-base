package com.io.iot.robot.base.presentation.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.stringResource

/** 縦向きの画面の枠。見出しは、右上の緊急停止ボタンを避ける。 */
@Composable
internal fun ScreenColumn(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.padding(top = 24.dp, bottom = 24.dp, end = STOP_BUTTON_AREA).semantics { heading() },
        )
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
            Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

/** 閉じるまで残す案内。 */
@Composable
internal fun Notice(
    text: String,
    onDismiss: () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
    ) {
        Row(
            Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.close)) }
        }
    }
}

@Composable
internal fun Notice(
    error: RobotError,
    onDismiss: () -> Unit,
) = Notice(stringResource(error.text), onDismiss)

/**
 * 人に確かめる案内。
 *
 * 別の窓で出すと緊急停止ボタンを覆うので、画面の中に場所を取る。
 */
@Composable
internal fun QuestionCard(
    question: String,
    modifier: Modifier = Modifier,
    answers: @Composable FlowRowScope.() -> Unit,
) {
    Card(
        modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(question, Modifier.semantics { liveRegion = LiveRegionMode.Assertive })
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), content = answers)
        }
    }
}

@Composable
internal fun DisconnectQuestion(onAnswer: (Boolean) -> Unit) {
    QuestionCard(
        stringResource(Res.string.disconnect_question),
        Modifier.padding(start = 8.dp, top = 8.dp, end = STOP_BUTTON_AREA),
    ) {
        Button(onClick = { onAnswer(false) }) { Text(stringResource(Res.string.disconnect_keep_sending)) }
        TextButton(onClick = { onAnswer(true) }) { Text(stringResource(Res.string.disconnect_confirm)) }
    }
}

@Composable
internal fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
}

@Composable
internal fun ErrorText(error: RobotError?) {
    if (error != null) {
        Text(
            stringResource(error.text),
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

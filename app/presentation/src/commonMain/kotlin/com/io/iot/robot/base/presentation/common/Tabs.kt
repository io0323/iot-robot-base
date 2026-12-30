package com.io.iot.robot.base.presentation.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.stringResource

/** 接続後の画面。 */
enum class RobotTab { DRIVE, PATROL, ACTIONS, HISTORY }

/** タブの並び。右上は、緊急停止ボタンのために空ける。 */
@Composable
internal fun RobotTabBar(
    current: RobotTab,
    onSelect: (RobotTab) -> Unit,
) {
    Box(
        Modifier.padding(top = 8.dp, end = STOP_BUTTON_AREA).heightIn(min = STOP_BUTTON_AREA - 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) { RobotTabs(current, onSelect) }
}

@Composable
internal fun RobotTabs(
    current: RobotTab,
    onSelect: (RobotTab) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        RobotTab.entries.forEach { tab ->
            val name =
                stringResource(
                    when (tab) {
                        RobotTab.DRIVE -> Res.string.tab_drive
                        RobotTab.PATROL -> Res.string.tab_patrol
                        RobotTab.ACTIONS -> Res.string.tab_actions
                        RobotTab.HISTORY -> Res.string.tab_history
                    },
                )
            val semantics =
                Modifier.semantics {
                    role = Role.Tab
                    selected = tab == current
                }
            // 色だけでなく、塗りと枠の違いでも見分けられるようにする
            if (tab == current) {
                Button(onClick = {}, modifier = semantics) { Text(name) }
            } else {
                OutlinedButton(onClick = { onSelect(tab) }, modifier = semantics) { Text(name) }
            }
        }
    }
}

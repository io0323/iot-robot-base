package com.io.iot.robot.base.presentation.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.stringResource

/** 接続後の画面。まだ作っていない画面は並べない。 */
enum class RobotTab { DRIVE, ACTIONS }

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
                        RobotTab.ACTIONS -> Res.string.tab_actions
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

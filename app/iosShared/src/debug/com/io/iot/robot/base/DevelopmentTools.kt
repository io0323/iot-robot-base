package com.io.iot.robot.base

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.io.iot.robot.base.presentation.common.PairingInput

/** シミュレーターから見た、開発用の PC（localhost）を許す。 */
internal const val ALLOW_DEVELOPMENT_ADDRESS = true

/** カメラのないシミュレーターで登録するため。 */
internal val developmentPaste: PairingInput? = { onText ->
    // 秘密の値を含むので、保存される状態（rememberSaveable）には置かない
    var text by remember { mutableStateOf("") }
    Column {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text("開発用：QRコードの文字列") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = { onText(text.trim()) }, enabled = text.isNotBlank()) { Text("この文字列で登録する") }
    }
}

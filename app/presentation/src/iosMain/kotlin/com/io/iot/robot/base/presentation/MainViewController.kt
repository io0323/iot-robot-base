package com.io.iot.robot.base.presentation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.ComposeUIViewController
import platform.UIKit.UIViewController

/**
 * iOS の組み立ては P5 で行う。
 *
 * 文字列リソースは、アプリへ写す設定が済むまで実行時に読めない。それまで文をここに置く。
 */
fun mainViewController(): UIViewController =
    ComposeUIViewController {
        MaterialTheme {
            Surface(Modifier.fillMaxSize()) {
                Box(contentAlignment = Alignment.Center) { Text("この端末ではまだ使えません") }
            }
        }
    }

package com.io.iot.robot.base.presentation

import androidx.compose.ui.window.ComposeUIViewController
import com.io.iot.robot.base.presentation.connect.ConnectScreen
import platform.UIKit.UIViewController

fun mainViewController(): UIViewController = ComposeUIViewController { ConnectScreen() }

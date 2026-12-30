package com.io.iot.robot.base

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.io.iot.robot.base.presentation.app.AppViewModel
import com.io.iot.robot.base.presentation.app.RobotApp
import com.io.iot.robot.base.presentation.app.Screen
import com.io.iot.robot.base.presentation.common.PairingInputs
import com.io.iot.robot.base.presentation.connect.NetworkAccess
import org.koin.android.ext.android.inject

/** ローカルネットワークの許可を、実行時に求める最初の版（Android 17）。 */
private const val LOCAL_NETWORK_PERMISSION_SDK = 37

class MainActivity : ComponentActivity() {
    private val viewModel: AppViewModel by inject()
    private var networkDenied = false

    private val networkRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            networkDenied = !granted
            updateNetworkAccess()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        updateNetworkAccess()
        val effects =
            AndroidDeviceEffects(this) { networkRequest.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }
        val inputs = PairingInputs(scanner = { onText -> QrScanner(this, onText) }, paste = developmentPaste)
        setContent {
            val state by viewModel.state.collectAsState()
            BackHandler(enabled = state.screen != Screen.CONNECT) { viewModel.back() }
            RobotApp(viewModel, effects, inputs)
        }
    }

    override fun onStart() {
        super.onStart()
        // 設定画面で許可して戻ったときのため
        updateNetworkAccess()
    }

    override fun onResume() {
        super.onResume()
        viewModel.onForeground()
    }

    // onStop は、次の画面が落ち着くまで数秒遅れることがある。その間も操縦が続かないよう、先に来る onPause で終える
    override fun onPause() {
        viewModel.onBackground()
        super.onPause()
    }

    private fun updateNetworkAccess() {
        val granted =
            Build.VERSION.SDK_INT < LOCAL_NETWORK_PERMISSION_SDK ||
                checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
        viewModel.connect.setNetworkAccess(
            when {
                granted -> NetworkAccess.GRANTED
                networkDenied -> NetworkAccess.DENIED
                else -> NetworkAccess.NEEDED
            },
        )
    }
}

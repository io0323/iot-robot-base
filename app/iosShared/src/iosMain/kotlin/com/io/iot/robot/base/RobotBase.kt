package com.io.iot.robot.base

import androidx.compose.ui.window.ComposeUIViewController
import com.io.iot.robot.base.data.local.KeychainTokenStore
import com.io.iot.robot.base.presentation.app.AppViewModel
import com.io.iot.robot.base.presentation.app.RobotApp
import com.io.iot.robot.base.presentation.common.PairingInputs
import com.io.iot.robot.base.presentation.connect.NetworkAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.dsl.koinApplication
import platform.Foundation.NSUserDefaults
import platform.UIKit.UIViewController

/** 許可を求める理由を説明したか。許可されたかどうかは、OS から知る方法がない。 */
private const val EXPLAINED_KEY = "network-access-explained"

/** アプリの組み立て。アプリが動いている間、1つだけ持つ。 */
class RobotBase {
    private val koin = koinApplication { modules(robotModule) }.koin

    // 画面を作り直しても、同じものを使う。二重にあると、操縦の指令も二重に出る
    private val viewModel: AppViewModel = koin.get()

    init {
        koin.get<CoroutineScope>().launch { koin.get<KeychainTokenStore>().removeLeftovers() }
        updateNetworkAccess()
    }

    fun makeViewController(host: ScreenHost): UIViewController {
        val effects = IosDeviceEffects(host, onRequestNetwork = ::allowSearch)
        val inputs = PairingInputs(scanner = { onText -> QrScanner(onText) }, paste = developmentPaste)
        return ComposeUIViewController { RobotApp(viewModel, effects, inputs) }
    }

    fun onForeground() {
        // 設定画面で許可して戻ったときのため、もう一度探す
        updateNetworkAccess()
        viewModel.onForeground()
    }

    fun onBackground() = viewModel.onBackground()

    /** 探し始めると、OS が許可を求める。 */
    private fun allowSearch() {
        NSUserDefaults.standardUserDefaults.setBool(true, EXPLAINED_KEY)
        updateNetworkAccess()
    }

    private fun updateNetworkAccess() {
        val explained = NSUserDefaults.standardUserDefaults.boolForKey(EXPLAINED_KEY)
        viewModel.connect.setNetworkAccess(if (explained) NetworkAccess.UNKNOWN else NetworkAccess.NEEDED)
    }
}

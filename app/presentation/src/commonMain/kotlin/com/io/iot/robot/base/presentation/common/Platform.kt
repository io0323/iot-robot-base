package com.io.iot.robot.base.presentation.common

import androidx.compose.runtime.Composable

/** 端末の動き。OS ごとの実装は、組み立てる側が渡す。 */
interface DeviceEffects {
    fun setLandscape(landscape: Boolean)

    fun setKeepScreenOn(keepOn: Boolean)

    fun vibrate()

    /** ローカルネットワークの許可を求める。結果は ConnectViewModel.setNetworkAccess で伝える。 */
    fun requestNetworkAccess()

    fun openAppSettings()

    object None : DeviceEffects {
        override fun setLandscape(landscape: Boolean) = Unit

        override fun setKeepScreenOn(keepOn: Boolean) = Unit

        override fun vibrate() = Unit

        override fun requestNetworkAccess() = Unit

        override fun openAppSettings() = Unit
    }
}

typealias PairingInput = @Composable (onText: (String) -> Unit) -> Unit

/**
 * 登録の文字列の入力方法。
 *
 * scanner が null なら、この端末では QR コードを読めない。paste は開発用のビルドだけが渡す。
 */
class PairingInputs(
    val scanner: PairingInput?,
    val paste: PairingInput?,
)

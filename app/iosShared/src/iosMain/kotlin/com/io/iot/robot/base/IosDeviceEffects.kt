package com.io.iot.robot.base

import com.io.iot.robot.base.presentation.common.DeviceEffects
import platform.AudioToolbox.AudioServicesPlaySystemSound
import platform.AudioToolbox.kSystemSoundID_Vibrate
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationOpenSettingsURLString

/** 画面の向きは、画面の入れ物だけが決められる。 */
interface ScreenHost {
    fun setLandscape(landscape: Boolean)
}

internal class IosDeviceEffects(
    private val host: ScreenHost,
    private val onRequestNetwork: () -> Unit,
) : DeviceEffects {
    override fun setLandscape(landscape: Boolean) = host.setLandscape(landscape)

    override fun setKeepScreenOn(keepOn: Boolean) {
        UIApplication.sharedApplication.idleTimerDisabled = keepOn
    }

    // 振動しない端末では、何も起きない
    override fun vibrate() = AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)

    override fun requestNetworkAccess() = onRequestNetwork()

    override fun openAppSettings() = openSettings()
}

internal fun openSettings() {
    val url = NSURL.URLWithString(UIApplicationOpenSettingsURLString) ?: return
    UIApplication.sharedApplication.openURL(url, options = emptyMap<Any?, Any>(), completionHandler = null)
}

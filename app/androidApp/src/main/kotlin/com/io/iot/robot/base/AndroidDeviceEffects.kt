package com.io.iot.robot.base

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.view.WindowManager
import com.io.iot.robot.base.presentation.common.DeviceEffects

private const val VIBRATION_MS = 300L

internal class AndroidDeviceEffects(
    private val activity: Activity,
    private val onRequestNetwork: () -> Unit,
) : DeviceEffects {
    override fun setLandscape(landscape: Boolean) {
        activity.requestedOrientation =
            if (landscape) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
    }

    override fun setKeepScreenOn(keepOn: Boolean) {
        if (keepOn) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun vibrate() {
        activity
            .getSystemService(Vibrator::class.java)
            .vibrate(VibrationEffect.createOneShot(VIBRATION_MS, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    override fun requestNetworkAccess() = onRequestNetwork()

    override fun openAppSettings() = activity.openAppSettings()
}

internal fun Activity.openAppSettings() {
    startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
    )
}

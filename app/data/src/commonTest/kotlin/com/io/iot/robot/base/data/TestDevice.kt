package com.io.iot.robot.base.data

import com.io.iot.robot.base.data.remote.ControlSocketFactory

/** その OS のアプリが使う部品。試験でも、本物を使う。 */
internal expect fun appControlSockets(): ControlSocketFactory

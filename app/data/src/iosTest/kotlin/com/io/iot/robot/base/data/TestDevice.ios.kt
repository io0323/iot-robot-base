package com.io.iot.robot.base.data

import com.io.iot.robot.base.data.remote.ControlSocketFactory
import com.io.iot.robot.base.data.remote.DarwinControlSocketFactory

internal actual fun appControlSockets(): ControlSocketFactory = DarwinControlSocketFactory()

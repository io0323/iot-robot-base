package com.io.iot.robot.base.data

import com.io.iot.robot.base.data.remote.ControlSocketFactory
import com.io.iot.robot.base.data.remote.KtorControlSocketFactory
import com.io.iot.robot.base.data.remote.createRobotHttpClient

internal actual fun appControlSockets(): ControlSocketFactory = KtorControlSocketFactory(createRobotHttpClient())

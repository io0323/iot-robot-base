package com.io.iot.robot.base.domain.patrol

import com.io.iot.robot.base.domain.robot.BatteryLevel
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.RobotStatus
import com.io.iot.robot.base.domain.robot.SafetyState

/** 巡回を始められない理由。カメラの不調は status に出ないので、始めようとしたときの応答で知る。 */
enum class PatrolBlock {
    NOT_CONNECTED,
    ROUTE,
    SAFETY,
    BUSY,
    OTHER_DEVICE,
    BATTERY_LOW,
    BATTERY_UNKNOWN,
}

/** 始められるなら null。最後に決めるのは本体で、これは押す前の案内に使う。 */
fun patrolBlock(
    status: RobotStatus?,
    /** 本体に保存してある設定。読めていなければ null。 */
    route: Route?,
): PatrolBlock? =
    when {
        status == null -> PatrolBlock.NOT_CONNECTED
        status.safety != SafetyState.OK -> PatrolBlock.SAFETY
        status.controller == Controller.OTHER -> PatrolBlock.OTHER_DEVICE
        status.mode != Mode.IDLE -> PatrolBlock.BUSY
        route?.isComplete != true -> PatrolBlock.ROUTE
        status.batteryLevel == BatteryLevel.UNKNOWN -> PatrolBlock.BATTERY_UNKNOWN
        status.batteryLevel != BatteryLevel.NORMAL -> PatrolBlock.BATTERY_LOW
        else -> null
    }

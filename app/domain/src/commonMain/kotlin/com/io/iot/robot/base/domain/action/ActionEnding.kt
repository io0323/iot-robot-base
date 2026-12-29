package com.io.iot.robot.base.domain.action

import com.io.iot.robot.base.domain.robot.RobotEvent

/** 再生の終わり方。UNKNOWN は、知らせが届かなかったか、知らない終わり方。 */
enum class ActionEnding { COMPLETED, CANCELLED, DISCONNECTED, SAFETY_STOP, BLOCKED, UNKNOWN }

/** actionId の再生が終わった知らせなら、その終わり方。ほかの出来事なら null。 */
fun RobotEvent.endingOf(actionId: String): ActionEnding? =
    if (kind == "action.finished" && detail == actionId) {
        ActionEnding.entries.firstOrNull { it.name.lowercase() == code } ?: ActionEnding.UNKNOWN
    } else {
        null
    }

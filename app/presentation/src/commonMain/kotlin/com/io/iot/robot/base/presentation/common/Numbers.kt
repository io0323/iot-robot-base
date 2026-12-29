package com.io.iot.robot.base.presentation.common

import kotlin.math.roundToInt

/** 小数第1位まで。共通の Kotlin には、桁数を決める書式がない。 */
internal fun oneDecimal(value: Double): String {
    val tenths = (value * 10).roundToInt()
    return "${tenths / 10}.${tenths % 10}"
}

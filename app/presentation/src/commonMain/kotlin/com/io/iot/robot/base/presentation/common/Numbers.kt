package com.io.iot.robot.base.presentation.common

import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.time.Instant

/** 小数第1位まで。共通の Kotlin には、桁数を決める書式がない。 */
internal fun oneDecimal(value: Double): String = fixed(value, digits = 1)

/** 末尾の 0 を省いた、小数第3位まで。 */
internal fun decimal(value: Double): String = fixed(value, digits = 3).trimEnd('0').trimEnd('.')

/** 1000 ms を "1.00" にする。点の刻みの 50 ms を区別できる桁にする。 */
internal fun seconds(timeMs: Int): String = fixed(timeMs / 1000.0, digits = 2)

/** 端末の地域の時刻で、"2026/10/03 07:05"。 */
internal fun dateTime(
    epochMs: Long,
    zone: TimeZone = TimeZone.currentSystemDefault(),
): String {
    val at = Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(zone)

    fun two(value: Int) = value.toString().padStart(2, '0')
    return "${at.year}/${two(at.month.number)}/${two(at.day)} ${two(at.hour)}:${two(at.minute)}"
}

private fun fixed(
    value: Double,
    digits: Int,
): String {
    val unit = 10.0.pow(digits).toLong()
    val scaled = (value * unit).roundToLong()
    val sign = if (scaled < 0) "-" else ""
    val fraction = (abs(scaled) % unit).toString().padStart(digits, '0')
    return "$sign${abs(scaled) / unit}.$fraction"
}

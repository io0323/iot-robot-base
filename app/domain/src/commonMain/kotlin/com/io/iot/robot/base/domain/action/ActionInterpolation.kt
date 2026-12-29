package com.io.iot.robot.base.domain.action

/** timeMs までに過ぎた最後の点。まだなければ null。 */
fun <T : ActionPoint> List<T>.latestAt(timeMs: Double): T? = lastOrNull { it.timeMs <= timeMs }

/**
 * 点の間を直線でつないだ角度。最初より前は最初の値、最後より後は最後の値。
 *
 * 本体の interpolate.py と同じ計算で、protocol/vectors/action の例にそろえる。検証に合格した点だけを渡す。
 */
fun List<ActionPoint.Head>.angleAt(timeMs: Double): Double {
    val index = indexOfLast { it.timeMs <= timeMs }
    if (index < 0) {
        return first().deg
    }
    val before = this[index]
    val after = getOrNull(index + 1) ?: return before.deg
    return before.deg + (after.deg - before.deg) * (timeMs - before.timeMs) / (after.timeMs - before.timeMs)
}

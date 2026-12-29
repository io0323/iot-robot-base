package com.io.iot.robot.base.domain.action

import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 確認の再生で描く姿勢。始めた場所を原点とし、前を x、左を y の正とする。
 *
 * 加減速や床の滑りは含めない。どちらへどれくらい動くかの目安に使う。
 */
data class ActionPose(
    val panDeg: Double,
    val tiltDeg: Double,
    val xM: Double,
    val yM: Double,
    val headingRad: Double,
    val eyes: EyePattern,
    val sound: SoundClip?,
)

/** 検証に合格した定義の、timeMs での姿勢。 */
fun ActionDefinition.poseAt(timeMs: Double): ActionPose {
    var x = 0.0
    var y = 0.0
    var heading = 0.0
    drive.orEmpty().forEachIndexed { index, point ->
        val end = min(timeMs, drive?.getOrNull(index + 1)?.timeMs?.toDouble() ?: durationMs.toDouble())
        val elapsedS = (end - point.timeMs) / 1000
        if (elapsedS > 0) {
            // 同じ速度の間は円弧を描く。その弦の向きは、始めと終わりの向きの真ん中になる
            val turn = point.angularRps * elapsedS
            val half = turn / 2
            val chord = point.linearMps * elapsedS * if (half == 0.0) 1.0 else sin(half) / half
            x += chord * cos(heading + half)
            y += chord * sin(heading + half)
            heading += turn
        }
    }
    return ActionPose(
        panDeg = pan?.angleAt(timeMs) ?: 0.0,
        tiltDeg = tilt?.angleAt(timeMs) ?: 0.0,
        xM = x,
        yM = y,
        headingRad = heading,
        eyes = eyes?.latestAt(timeMs)?.pattern ?: EyePattern.NORMAL,
        sound = sound?.latestAt(timeMs)?.clip,
    )
}

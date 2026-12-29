package com.io.iot.robot.base.domain.action

import com.io.iot.robot.base.domain.robot.RobotConstants.Action
import kotlin.math.roundToInt

/** 選んだ点。 */
data class PointRef(
    val track: ActionTrack,
    val index: Int,
)

/** 編集した結果と、その点の新しい場所。点は時刻の順に並べ直すので、場所が変わりうる。 */
data class PointEdit(
    val definition: ActionDefinition,
    val point: PointRef,
)

/** 50 ms 刻みの、一番近い時刻。 */
fun snapTime(timeMs: Double): Int = (timeMs / Action.TIME_STEP_MS).roundToInt() * Action.TIME_STEP_MS

/** 長さの中で、点を置ける最後の時刻。 */
val ActionDefinition.lastTimeMs: Int get() = durationMs / Action.TIME_STEP_MS * Action.TIME_STEP_MS

/** 点を足す。その時刻にもう点があれば足さず、その点を返す。値は、その時刻に今まで取っていた値にする。 */
fun ActionDefinition.addPoint(
    track: ActionTrack,
    timeMs: Double,
): PointEdit {
    val time = snapTime(timeMs).coerceIn(0, lastTimeMs)
    val points = points(track)
    val existing = points.indexOfFirst { it.timeMs == time }
    if (existing >= 0) {
        return PointEdit(this, PointRef(track, existing))
    }
    val before = points.lastOrNull { it.timeMs < time }
    val point =
        when (track) {
            ActionTrack.PAN -> ActionPoint.Head(time, angleBetween(pan, time))

            ActionTrack.TILT -> ActionPoint.Head(time, angleBetween(tilt, time))

            // 走る値を写すと、足しただけで動きが伸びる。止まる値から始める
            ActionTrack.DRIVE -> ActionPoint.Drive(time, linearMps = 0.0, angularRps = 0.0)

            ActionTrack.EYES -> before?.at(time) ?: ActionPoint.Eyes(time, EyePattern.NORMAL)

            ActionTrack.SOUND -> before?.at(time) ?: ActionPoint.Sound(time, SoundClip.BEEP_OK)
        }
    return place(track, points, point)
}

/** 帯の空いている最初の時刻に点を足す。空きがなければ null。 */
fun ActionDefinition.addPointAfter(
    track: ActionTrack,
    timeMs: Int,
): PointEdit? {
    val used = points(track).mapTo(mutableSetOf()) { it.timeMs }
    val free = (0..lastTimeMs step Action.TIME_STEP_MS).filter { it !in used }
    val time = free.firstOrNull { it > timeMs } ?: free.lastOrNull() ?: return null
    return addPoint(track, time.toDouble())
}

/** 点を動かす。長さの外へは出さない。ほかの点と重なったら、並びはそのままで不合格になる。 */
fun ActionDefinition.movePoint(
    point: PointRef,
    timeMs: Double,
): PointEdit {
    val points = points(point.track)
    val time = snapTime(timeMs).coerceIn(0, lastTimeMs)
    return place(point.track, points - points[point.index], points[point.index].at(time))
}

/** 値を変える。時刻は変えない。 */
fun ActionDefinition.changePoint(
    point: PointRef,
    value: ActionPoint,
): ActionDefinition {
    val points = points(point.track).toMutableList()
    points[point.index] = value.at(points[point.index].timeMs)
    return with(point.track, points)
}

fun ActionDefinition.removePoint(point: PointRef): ActionDefinition =
    with(point.track, points(point.track).filterIndexed { index, _ -> index != point.index })

/** 長さを変える。はみ出す点は消さない。検証が不合格として示す。 */
fun ActionDefinition.changeDuration(durationMs: Double): ActionDefinition =
    copy(durationMs = snapTime(durationMs).coerceIn(Action.DURATION_MIN_MS, Action.DURATION_MAX_MS))

/** 複製。名前は上限の長さに収める。 */
fun ActionDefinition.duplicate(
    id: String,
    suffix: String,
): ActionDefinition {
    val room = Action.NAME_MAX_CHARS - suffix.characterCount()
    return copy(id = id, name = name.firstCharacters(room) + suffix)
}

private fun ActionDefinition.place(
    track: ActionTrack,
    others: List<ActionPoint>,
    point: ActionPoint,
): PointEdit {
    val index = others.count { it.timeMs <= point.timeMs }
    val points = others.take(index) + point + others.drop(index)
    return PointEdit(with(track, points), PointRef(track, index))
}

/** 編集中の点は同じ時刻に重なりうるので、重なった間では割り算をしない。 */
private fun angleBetween(
    points: List<ActionPoint.Head>?,
    timeMs: Int,
): Double {
    val distinct = points.orEmpty().distinctBy { it.timeMs }
    return if (distinct.isEmpty()) 0.0 else (distinct.angleAt(timeMs.toDouble()) * 10).roundToInt() / 10.0
}

/** 絵文字の途中で切らない。 */
private fun String.firstCharacters(count: Int): String {
    var seen = 0
    val end = indices.firstOrNull { !this[it].isLowSurrogate() && ++seen > count } ?: length
    return substring(0, end)
}

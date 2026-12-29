package com.io.iot.robot.base.domain.action

import com.io.iot.robot.base.domain.robot.RobotConstants.Action
import com.io.iot.robot.base.domain.robot.RobotConstants.Head
import kotlin.math.abs

/** 不合格の理由。決まりは 33-behavior-api.md の「定義の検証」。 */
enum class ActionRule {
    ID_FORMAT,
    NAME_LENGTH,
    NAME_CHARACTERS,
    DURATION_RANGE,
    POINT_COUNT,
    TIME_STEP,
    TIME_RANGE,
    TIME_ORDER,
    AFTER_END,
    PAN_RANGE,
    TILT_RANGE,
    HEAD_SPEED,
    LINEAR_RANGE,
    ANGULAR_RANGE,
    LAST_DRIVE,
}

/** track と index は、帯と点の場所。全体の決まりでは null。 */
data class ActionProblem(
    val rule: ActionRule,
    val track: ActionTrack? = null,
    val index: Int? = null,
) {
    /** 本体の応答の path と同じ書き方。 */
    val path: String
        get() {
            val field =
                when (rule) {
                    ActionRule.ID_FORMAT -> "id"
                    ActionRule.NAME_LENGTH, ActionRule.NAME_CHARACTERS -> "name"
                    ActionRule.DURATION_RANGE -> "duration_ms"
                    ActionRule.TIME_STEP, ActionRule.TIME_RANGE -> "t"
                    ActionRule.PAN_RANGE, ActionRule.TILT_RANGE -> "deg"
                    ActionRule.LINEAR_RANGE -> "linear_mps"
                    ActionRule.ANGULAR_RANGE -> "angular_rps"
                    else -> null
                }
            if (track == null) {
                return field.orEmpty()
            }
            return "tracks.${track.key}" + (index?.let { "[$it]" } ?: "") + (field?.let { ".$it" } ?: "")
        }
}

/**
 * 不合格の点をすべて返す。空なら合格。
 *
 * 本体は最初の1件だけを返す。それと同じものが先頭に来るように、同じ順番で調べる。
 */
fun ActionDefinition.problems(): List<ActionProblem> =
    buildList {
        addAll(headerProblems())
        ActionTrack.entries.forEach { addAll(valueProblems(it)) }
        ActionTrack.entries.forEach { addAll(timeProblems(it)) }
        addAll(speedProblems(ActionTrack.PAN, pan.orEmpty()))
        addAll(speedProblems(ActionTrack.TILT, tilt.orEmpty()))
        val last = drive?.lastOrNull()
        if (last != null && (last.linearMps != 0.0 || last.angularRps != 0.0)) {
            add(ActionProblem(ActionRule.LAST_DRIVE, ActionTrack.DRIVE, drive.lastIndex))
        }
    }

/** 文字の数。絵文字も1文字と数える本体にそろえる。Kotlin の length では2になる。 */
fun String.characterCount(): Int = count { !it.isLowSurrogate() }

private val ID = Regex("[A-Za-z0-9_-]{1,${Action.ID_MAX_CHARS}}")

fun isActionId(text: String): Boolean = ID.matches(text)

private fun ActionDefinition.headerProblems() =
    buildList {
        if (!isActionId(id)) add(ActionProblem(ActionRule.ID_FORMAT))
        if (name.characterCount() !in 1..Action.NAME_MAX_CHARS) add(ActionProblem(ActionRule.NAME_LENGTH))
        if ('\u0000' in name) add(ActionProblem(ActionRule.NAME_CHARACTERS))
        if (durationMs !in Action.DURATION_MIN_MS..Action.DURATION_MAX_MS) {
            add(ActionProblem(ActionRule.DURATION_RANGE))
        }
    }

private fun ActionDefinition.valueProblems(track: ActionTrack): List<ActionProblem> =
    buildList {
        val points = points(track)
        if (points.size > Action.MAX_POINTS_PER_TRACK) {
            add(ActionProblem(ActionRule.POINT_COUNT, track))
        }
        points.forEachIndexed { index, point ->
            fun check(
                rule: ActionRule,
                passed: Boolean,
            ) {
                if (!passed) add(ActionProblem(rule, track, index))
            }
            check(ActionRule.TIME_RANGE, point.timeMs in 0..Action.DURATION_MAX_MS)
            check(ActionRule.TIME_STEP, point.timeMs % Action.TIME_STEP_MS == 0)
            // 範囲の外だけでなく、NaN も不合格にする
            when (point) {
                is ActionPoint.Head -> {
                    if (track == ActionTrack.PAN) {
                        check(ActionRule.PAN_RANGE, point.deg in Head.PAN_MIN_DEG..Head.PAN_MAX_DEG)
                    } else {
                        check(ActionRule.TILT_RANGE, point.deg in Head.TILT_MIN_DEG..Head.TILT_MAX_DEG)
                    }
                }

                is ActionPoint.Drive -> {
                    val linear = -Action.BACKWARD_MAX_MPS..Action.LINEAR_MAX_MPS
                    check(ActionRule.LINEAR_RANGE, point.linearMps in linear)
                    val angular = -Action.ANGULAR_MAX_RPS..Action.ANGULAR_MAX_RPS
                    check(ActionRule.ANGULAR_RANGE, point.angularRps in angular)
                }

                is ActionPoint.Eyes, is ActionPoint.Sound -> {}
            }
        }
    }

private fun ActionDefinition.timeProblems(track: ActionTrack): List<ActionProblem> {
    val points = points(track)
    return points.indices.mapNotNull { index ->
        val timeMs = points[index].timeMs
        when {
            index > 0 && timeMs <= points[index - 1].timeMs -> ActionProblem(ActionRule.TIME_ORDER, track, index)
            timeMs > durationMs -> ActionProblem(ActionRule.AFTER_END, track, index)
            else -> null
        }
    }
}

private fun speedProblems(
    track: ActionTrack,
    points: List<ActionPoint.Head>,
): List<ActionProblem> =
    (1..points.lastIndex).mapNotNull { index ->
        val before = points[index - 1]
        val after = points[index]
        val elapsedMs = after.timeMs - before.timeMs
        // 時刻の誤りは、別の理由として示してある
        val tooFast =
            elapsedMs > 0 && abs(after.deg - before.deg) * 1000 / elapsedMs > Head.MAX_DPS + ROUNDING_DPS
        if (tooFast) ActionProblem(ActionRule.HEAD_SPEED, track, index) else null
    }

/** 6.3 − 0.3 のような計算の丸めで、上限ちょうどの傾きを断らないための幅。本体と同じ値。 */
private const val ROUNDING_DPS = 1e-6

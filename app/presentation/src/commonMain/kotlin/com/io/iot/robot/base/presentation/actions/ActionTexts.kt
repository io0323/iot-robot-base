package com.io.iot.robot.base.presentation.actions

import androidx.compose.runtime.Composable
import com.io.iot.robot.base.domain.action.ActionEnding
import com.io.iot.robot.base.domain.action.ActionPoint
import com.io.iot.robot.base.domain.action.ActionProblem
import com.io.iot.robot.base.domain.action.ActionRule
import com.io.iot.robot.base.domain.action.ActionTrack
import com.io.iot.robot.base.domain.action.EyePattern
import com.io.iot.robot.base.domain.action.SoundClip
import com.io.iot.robot.base.domain.robot.RobotConstants.Action
import com.io.iot.robot.base.domain.robot.RobotConstants.Head
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.presentation.common.decimal
import com.io.iot.robot.base.presentation.common.seconds
import com.io.iot.robot.base.presentation.common.text
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal val ActionEnding.text: StringResource
    get() =
        when (this) {
            ActionEnding.COMPLETED -> Res.string.ending_completed
            ActionEnding.CANCELLED -> Res.string.ending_cancelled
            ActionEnding.DISCONNECTED -> Res.string.ending_disconnected
            ActionEnding.SAFETY_STOP -> Res.string.ending_safety_stop
            ActionEnding.BLOCKED -> Res.string.ending_blocked
            ActionEnding.UNKNOWN -> Res.string.ending_unknown
        }

/** 本体は、原因の違う断りを同じ番号で返すことがある。何をしようとしたかで文を分ける。 */
internal val ActionFailure.text: StringResource
    get() =
        when {
            operation == ActionOperation.DRAFT -> Res.string.action_draft_failed
            operation == ActionOperation.SAVE && error == RobotError.INVALID_STATE -> Res.string.action_save_refused
            operation == ActionOperation.DELETE && error == RobotError.INVALID_STATE -> Res.string.action_delete_refused
            operation == ActionOperation.PLAY && error == RobotError.NOT_FOUND -> Res.string.action_play_not_found
            else -> error.text
        }

internal val ActionTrack.text: StringResource
    get() =
        when (this) {
            ActionTrack.PAN -> Res.string.track_pan
            ActionTrack.TILT -> Res.string.track_tilt
            ActionTrack.DRIVE -> Res.string.track_drive
            ActionTrack.EYES -> Res.string.track_eyes
            ActionTrack.SOUND -> Res.string.track_sound
        }

internal val EyePattern.text: StringResource
    get() =
        when (this) {
            EyePattern.NORMAL -> Res.string.eyes_normal
            EyePattern.HAPPY -> Res.string.eyes_happy
            EyePattern.ALERT -> Res.string.eyes_alert
            EyePattern.SLEEPY -> Res.string.eyes_sleepy
            EyePattern.BLINK -> Res.string.eyes_blink
            EyePattern.OFF -> Res.string.eyes_off
        }

internal val SoundClip.text: StringResource
    get() =
        when (this) {
            SoundClip.BEEP_OK -> Res.string.sound_beep_ok
            SoundClip.BEEP_ALERT -> Res.string.sound_beep_alert
            SoundClip.BEEP_ERROR -> Res.string.sound_beep_error
            SoundClip.MELODY_HAPPY -> Res.string.sound_melody_happy
            SoundClip.MELODY_SLEEP -> Res.string.sound_melody_sleep
        }

/** 点の時刻と値。読み上げにも使う。 */
@Composable
internal fun pointText(point: ActionPoint): String {
    val value =
        when (point) {
            is ActionPoint.Head -> {
                stringResource(Res.string.point_head, decimal(point.deg))
            }

            is ActionPoint.Drive -> {
                stringResource(Res.string.point_drive, decimal(point.linearMps), decimal(point.angularRps))
            }

            is ActionPoint.Eyes -> {
                stringResource(point.pattern.text)
            }

            is ActionPoint.Sound -> {
                stringResource(point.clip.text)
            }
        }
    return stringResource(Res.string.point_at, seconds(point.timeMs), value)
}

/** 不合格の場所と理由と、直し方。 */
@Composable
internal fun problemText(problem: ActionProblem): String {
    val reason = ruleText(problem.rule)
    val track = problem.track?.let { stringResource(it.text) } ?: return reason
    val index = problem.index ?: return stringResource(Res.string.problem_track, track, reason)
    return stringResource(Res.string.problem_point, track, (index + 1).toString(), reason)
}

@Composable
internal fun ruleText(rule: ActionRule): String =
    when (rule) {
        ActionRule.ID_FORMAT -> {
            stringResource(Res.string.rule_id)
        }

        ActionRule.NAME_LENGTH -> {
            stringResource(Res.string.rule_name_length, Action.NAME_MAX_CHARS.toString())
        }

        ActionRule.NAME_CHARACTERS -> {
            stringResource(Res.string.rule_name_characters)
        }

        ActionRule.DURATION_RANGE -> {
            stringResource(
                Res.string.rule_duration,
                decimal(Action.DURATION_MIN_MS / 1000.0),
                decimal(Action.DURATION_MAX_MS / 1000.0),
            )
        }

        ActionRule.POINT_COUNT -> {
            stringResource(Res.string.rule_point_count, Action.MAX_POINTS_PER_TRACK.toString())
        }

        ActionRule.TIME_STEP -> {
            stringResource(Res.string.rule_time_step, Action.TIME_STEP_MS.toString())
        }

        ActionRule.TIME_RANGE -> {
            stringResource(Res.string.rule_time_range, decimal(Action.DURATION_MAX_MS / 1000.0))
        }

        ActionRule.TIME_ORDER -> {
            stringResource(Res.string.rule_time_order)
        }

        ActionRule.AFTER_END -> {
            stringResource(Res.string.rule_after_end)
        }

        ActionRule.PAN_RANGE -> {
            stringResource(Res.string.rule_angle, decimal(Head.PAN_MIN_DEG), decimal(Head.PAN_MAX_DEG))
        }

        ActionRule.TILT_RANGE -> {
            stringResource(Res.string.rule_angle, decimal(Head.TILT_MIN_DEG), decimal(Head.TILT_MAX_DEG))
        }

        ActionRule.HEAD_SPEED -> {
            stringResource(Res.string.rule_head_speed, decimal(Head.MAX_DPS))
        }

        ActionRule.LINEAR_RANGE -> {
            stringResource(
                Res.string.rule_linear,
                decimal(-Action.BACKWARD_MAX_MPS),
                decimal(Action.LINEAR_MAX_MPS),
            )
        }

        ActionRule.ANGULAR_RANGE -> {
            stringResource(
                Res.string.rule_angular,
                decimal(-Action.ANGULAR_MAX_RPS),
                decimal(Action.ANGULAR_MAX_RPS),
            )
        }

        ActionRule.LAST_DRIVE -> {
            stringResource(Res.string.rule_last_drive)
        }
    }

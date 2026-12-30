package com.io.iot.robot.base.presentation.patrol

import androidx.compose.runtime.Composable
import com.io.iot.robot.base.domain.patrol.MissReason
import com.io.iot.robot.base.domain.patrol.PatrolBlock
import com.io.iot.robot.base.domain.patrol.RouteRule
import com.io.iot.robot.base.domain.patrol.RunResult
import com.io.iot.robot.base.domain.robot.PatrolPhase
import com.io.iot.robot.base.domain.robot.PatrolProgress
import com.io.iot.robot.base.domain.robot.RobotConstants.Patrol
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.presentation.common.text
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal val PatrolBlock.text: StringResource
    get() =
        when (this) {
            PatrolBlock.NOT_CONNECTED -> Res.string.patrol_block_not_connected
            PatrolBlock.ROUTE -> Res.string.patrol_block_route
            PatrolBlock.SAFETY -> Res.string.patrol_block_safety
            PatrolBlock.BUSY -> Res.string.patrol_block_busy
            PatrolBlock.OTHER_DEVICE -> Res.string.patrol_block_other
            PatrolBlock.BATTERY_LOW -> Res.string.patrol_block_battery_low
            PatrolBlock.BATTERY_UNKNOWN -> Res.string.patrol_block_battery_unknown
        }

/** 同じ理由でも、何をしようとしたかで次にできることが違うものは、文を分ける。 */
internal val PatrolFailure.text: StringResource
    get() =
        when (operation) {
            PatrolOperation.START -> {
                when (error) {
                    RobotError.ROUTE_INCOMPLETE -> Res.string.patrol_block_route
                    RobotError.BATTERY_LOW -> Res.string.patrol_block_battery_low
                    RobotError.SAFETY_NOT_OK -> Res.string.patrol_block_safety
                    RobotError.INVALID_STATE -> Res.string.patrol_block_busy
                    RobotError.CONTROL_BUSY -> Res.string.patrol_block_other
                    RobotError.BACKEND_UNAVAILABLE -> Res.string.patrol_start_camera
                    RobotError.NO_RESPONSE -> Res.string.patrol_start_no_response
                    else -> error.text
                }
            }

            PatrolOperation.STOP -> {
                when (error) {
                    RobotError.CONTROL_BUSY -> Res.string.patrol_stop_busy
                    RobotError.NO_RESPONSE, RobotError.NOT_CONNECTED -> Res.string.patrol_stop_no_response
                    else -> error.text
                }
            }
        }

internal val RouteFailure.text: StringResource
    get() =
        when {
            operation == RouteOperation.SAVE && error == RobotError.INVALID_STATE -> Res.string.route_save_patrolling
            operation == RouteOperation.SAVE && error == RobotError.INVALID_REQUEST -> Res.string.route_save_refused
            else -> error.text
        }

/** 終わっていない巡回では、result が null。 */
internal val RunResult?.text: StringResource
    get() =
        when (this) {
            RunResult.COMPLETED -> Res.string.result_completed
            RunResult.RETURN_FAILED -> Res.string.result_return_failed
            RunResult.CANCELLED -> Res.string.result_cancelled
            RunResult.SAFETY_STOP -> Res.string.result_safety_stop
            RunResult.POWER_LOSS -> Res.string.result_power_loss
            RunResult.UNKNOWN -> Res.string.result_unknown
            null -> Res.string.result_running
        }

internal val MissReason?.text: StringResource
    get() =
        when (this) {
            MissReason.NOT_FOUND -> Res.string.miss_not_found
            MissReason.BLOCKED -> Res.string.miss_blocked
            MissReason.LOST -> Res.string.miss_lost
            MissReason.LOW_BATTERY -> Res.string.miss_low_battery
            MissReason.UNKNOWN, null -> Res.string.miss_unknown
        }

@Composable
internal fun progressText(progress: PatrolProgress?): String =
    when (progress?.phase) {
        PatrolPhase.OUTBOUND -> {
            // 始めた直後は、まだどの地点にも向かっていない
            if (progress.index == 0) {
                stringResource(Res.string.patrol_unknown)
            } else {
                val (index, total) = progress.index.toString() to progress.total.toString()
                stringResource(Res.string.patrol_moving, index, total, progress.waypointName)
            }
        }

        PatrolPhase.RETURNING -> {
            stringResource(Res.string.patrol_returning)
        }

        PatrolPhase.UNKNOWN, null -> {
            stringResource(Res.string.patrol_unknown)
        }
    }

@Composable
internal fun ruleText(rule: RouteRule): String =
    when (rule) {
        RouteRule.NAME_LENGTH -> {
            stringResource(Res.string.rule_name_length, Patrol.NAME_MAX_CHARS.toString())
        }

        RouteRule.NAME_CHARACTERS -> {
            stringResource(Res.string.rule_name_characters)
        }

        RouteRule.MARKER_RANGE -> {
            stringResource(
                Res.string.rule_marker_range,
                Patrol.MARKER_ID_MIN.toString(),
                Patrol.MARKER_ID_MAX.toString(),
            )
        }

        RouteRule.WAYPOINT_COUNT -> {
            stringResource(Res.string.rule_waypoint_count, Patrol.MAX_WAYPOINTS.toString())
        }

        RouteRule.ID_FORMAT -> {
            stringResource(Res.string.rule_route_id)
        }

        RouteRule.ID_USED_TWICE -> {
            stringResource(Res.string.rule_id_twice)
        }

        RouteRule.MARKER_USED_TWICE -> {
            stringResource(Res.string.rule_marker_twice)
        }

        RouteRule.TEMP_ORDER -> {
            stringResource(Res.string.rule_temp_order)
        }

        RouteRule.HUMID_ORDER -> {
            stringResource(Res.string.rule_humid_order)
        }

        RouteRule.WARN_FORMAT, RouteRule.WARN_MISSING -> {
            stringResource(Res.string.rule_warn_missing)
        }

        RouteRule.WARN_DRIVES -> {
            stringResource(Res.string.rule_warn_drives)
        }
    }

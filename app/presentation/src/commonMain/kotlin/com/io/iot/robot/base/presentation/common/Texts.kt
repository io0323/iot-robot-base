package com.io.iot.robot.base.presentation.common

import com.io.iot.robot.base.domain.robot.ConnectionError
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.StringResource

/** 停止理由に対して、人ができること。 */
internal enum class StopAction { ACKNOWLEDGE, RELEASE, NONE }

internal data class StopText(
    val title: StringResource,
    val guide: StringResource,
    val action: StopAction,
)

/** 理由を増やしたら、ここがコンパイルできなくなる。文言の抜けを防ぐため else を書かない。 */
internal val StopReason.text: StopText
    get() =
        when (this) {
            StopReason.COMM_LOST -> {
                StopText(Res.string.reason_comm_lost_title, Res.string.reason_comm_lost_guide, StopAction.ACKNOWLEDGE)
            }

            StopReason.CLIFF -> {
                StopText(Res.string.reason_cliff_title, Res.string.reason_cliff_guide, StopAction.ACKNOWLEDGE)
            }

            StopReason.TILT -> {
                StopText(Res.string.reason_tilt_title, Res.string.reason_tilt_guide, StopAction.ACKNOWLEDGE)
            }

            StopReason.BEHAVIOR_LOST -> {
                StopText(
                    Res.string.reason_behavior_lost_title,
                    Res.string.reason_behavior_lost_guide,
                    StopAction.ACKNOWLEDGE,
                )
            }

            StopReason.LOW_BATTERY -> {
                StopText(Res.string.reason_low_battery_title, Res.string.reason_low_battery_guide, StopAction.NONE)
            }

            StopReason.SENSOR_FAULT -> {
                StopText(
                    Res.string.reason_sensor_fault_title,
                    Res.string.reason_sensor_fault_guide,
                    StopAction.ACKNOWLEDGE,
                )
            }

            StopReason.RESTARTED -> {
                StopText(Res.string.reason_restarted_title, Res.string.reason_restarted_guide, StopAction.ACKNOWLEDGE)
            }

            StopReason.APP_ESTOP -> {
                StopText(Res.string.reason_app_estop_title, Res.string.reason_app_estop_guide, StopAction.RELEASE)
            }

            StopReason.DRIVE_POWER_OFF -> {
                StopText(
                    Res.string.reason_drive_power_off_title,
                    Res.string.reason_drive_power_off_guide,
                    StopAction.RELEASE,
                )
            }

            StopReason.API_LOST -> {
                StopText(Res.string.reason_api_lost_title, Res.string.reason_api_lost_guide, StopAction.ACKNOWLEDGE)
            }

            StopReason.UNKNOWN -> {
                StopText(Res.string.reason_unknown_title, Res.string.reason_unknown_guide, StopAction.NONE)
            }
        }

/** 前後とも床がないときは、確認しても動けない。持ち上げたままで確認させない。 */
internal val noFloorText =
    StopText(Res.string.reason_no_floor_title, Res.string.reason_no_floor_guide, StopAction.ACKNOWLEDGE)

internal val RobotError.text: StringResource
    get() =
        when (this) {
            RobotError.INVALID_REQUEST -> Res.string.error_invalid_request
            RobotError.UNAUTHORIZED -> Res.string.connection_unauthorized
            RobotError.PAIRING_CLOSED -> Res.string.error_pairing_closed
            RobotError.PAIRING_FAILED -> Res.string.error_pairing_failed
            RobotError.NOT_CONTROLLER -> Res.string.error_not_controller
            RobotError.CONTROL_BUSY -> Res.string.drive_other_controller
            RobotError.INVALID_STATE -> Res.string.error_invalid_state
            RobotError.REVISION_CONFLICT -> Res.string.error_revision_conflict
            RobotError.SAFETY_NOT_OK -> Res.string.error_safety_not_ok
            RobotError.REASON_REMAINS -> Res.string.error_reason_remains
            RobotError.ROUTE_INCOMPLETE -> Res.string.error_route_incomplete
            RobotError.BATTERY_LOW -> Res.string.error_battery_low
            RobotError.ACTION_INVALID -> Res.string.error_action_invalid
            RobotError.BUILTIN_READONLY -> Res.string.error_builtin_readonly
            RobotError.ACTION_LIMIT -> Res.string.error_action_limit
            RobotError.ACTIONS_TOO_LARGE -> Res.string.error_actions_too_large
            RobotError.ACTION_IN_USE -> Res.string.error_action_in_use
            RobotError.NOT_FOUND -> Res.string.error_not_found
            RobotError.BACKEND_UNAVAILABLE -> Res.string.error_backend_unavailable
            RobotError.NOT_CONNECTED -> Res.string.error_not_connected
            RobotError.NO_RESPONSE -> Res.string.error_no_response
            RobotError.ADDRESS_NOT_ALLOWED -> Res.string.connection_address
            RobotError.PROTOCOL_MISMATCH -> Res.string.connection_version
            RobotError.INVALID_QR -> Res.string.error_invalid_qr
            RobotError.ROBOT_MISMATCH -> Res.string.error_robot_mismatch
            RobotError.SECRET_UNREADABLE -> Res.string.connection_secret
            RobotError.STORAGE_FAILED -> Res.string.error_storage_failed
            RobotError.NOT_SUPPORTED -> Res.string.not_supported
            RobotError.NETWORK_DENIED -> Res.string.network_denied_local
            RobotError.UNKNOWN -> Res.string.error_unknown
        }

internal val ConnectionError.text: StringResource
    get() =
        when (this) {
            ConnectionError.UNAUTHORIZED -> Res.string.connection_unauthorized
            ConnectionError.PROTOCOL_MISMATCH -> Res.string.connection_version
            ConnectionError.TOO_MANY_CLIENTS -> Res.string.connection_too_many
            ConnectionError.ADDRESS_NOT_ALLOWED -> Res.string.connection_address
            ConnectionError.SECRET_UNREADABLE -> Res.string.connection_secret
            ConnectionError.NOT_SUPPORTED -> Res.string.not_supported
        }

internal val Mode.text: StringResource
    get() =
        when (this) {
            Mode.BOOT -> Res.string.mode_boot
            Mode.IDLE -> Res.string.mode_idle
            Mode.MANUAL -> Res.string.mode_manual
            Mode.PATROL -> Res.string.mode_patrol
            Mode.ACTION -> Res.string.mode_action
            Mode.UNKNOWN -> Res.string.mode_unknown
        }

internal val SafetyState.text: StringResource
    get() =
        when (this) {
            SafetyState.OK -> Res.string.safety_ok
            SafetyState.SAFE_STOP -> Res.string.safety_safe_stop
            SafetyState.E_STOP -> Res.string.safety_e_stop
            SafetyState.UNKNOWN -> Res.string.safety_unknown
        }

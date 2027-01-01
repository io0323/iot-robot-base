// tools/gen.py が protocol/constants.json から作る。手で直さない。
package com.io.iot.robot.base.domain.robot

object RobotConstants {
    object Protocol {
        const val VERSION: Int = 1
        const val PORT: Int = 8080
        const val WS_MAX_MESSAGE_BYTES: Int = 65536
        const val WS_MAX_CLIENTS: Int = 5
        const val WS_MOTION_MAX_PER_S: Int = 40
        const val IPC_MAX_MESSAGE_BYTES: Int = 1048576
        const val PING_INTERVAL_MS: Int = 1000
        const val APP_DISCONNECT_AFTER_MS: Int = 3000
        const val ROBOT_DISCONNECT_AFTER_MS: Int = 5000
        const val IDEMPOTENCY_TTL_MS: Int = 300000
        const val IDEMPOTENCY_MAX_ENTRIES: Int = 256
        const val STATUS_HZ: Int = 5
        const val WS_CLOSE_UNAUTHORIZED: Int = 4401
        const val WS_CLOSE_VERSION_MISMATCH: Int = 4409
        const val WS_CLOSE_MESSAGE_TOO_BIG: Int = 4413
        const val VIDEO_HEADER_BYTES: Int = 16
        const val WS_CLOSE_IDLE: Int = 4408
        const val WS_CLOSE_TOO_MANY_CLIENTS: Int = 4429
        const val HTTP_MAX_BODY_BYTES: Int = 65536
    }

    object Ipc {
        const val RECONNECT_INTERVAL_MS: Int = 200
        const val TELEMETRY_HZ: Int = 20
        const val SAFETY_HZ: Int = 5
        const val STATE_HZ: Int = 5
        const val PEER_TIMEOUT_MS: Int = 600
        const val ESTOP_RESULT_TIMEOUT_MS: Int = 200
        const val BEHAVIOR_RESULT_TIMEOUT_MS: Int = 1500
        const val STORE_RESULT_TIMEOUT_MS: Int = 5000
        const val EVENT_QUEUE_MAX: Int = 100
    }

    object Drive {
        const val PERIOD_MS: Int = 100
        const val MIN_INTERVAL_MS: Int = 50
        const val TTL_MAX_MS: Int = 300
        const val FIRST_COMMAND_TIMEOUT_MS: Int = 1000
        const val FORWARD_MAX_MPS: Double = 0.5
        const val FORWARD_DEFAULT_MPS: Double = 0.3
        const val BACKWARD_MAX_MPS: Double = 0.15
        const val ANGULAR_MAX_RPS: Double = 1.5
        const val ANGULAR_DEFAULT_RPS: Double = 1.0
        const val ACCEL_MPS2: Double = 0.5
        const val DECEL_MPS2: Double = 1.0
        const val EMERGENCY_DECEL_MPS2: Double = 2.0
        const val STOP_WAIT_MS: Int = 1000
        const val STOP_SPEED_MPS: Double = 0.02
    }

    object Head {
        const val PAN_MIN_DEG: Double = -80.0
        const val PAN_MAX_DEG: Double = 80.0
        const val TILT_MIN_DEG: Double = -20.0
        const val TILT_MAX_DEG: Double = 45.0
        const val MAX_DPS: Double = 120.0
        const val SETTLE_MS: Int = 500
    }

    object ControlLoop {
        const val PERIOD_MS: Int = 20
        const val MAX_CONSECUTIVE_OVERRUNS: Int = 5
        const val BEHAVIOR_BEAT_INTERVAL_MS: Int = 100
        const val BEHAVIOR_BEAT_TIMEOUT_MS: Int = 300
        const val API_BEAT_INTERVAL_MS: Int = 100
        const val API_BEAT_TIMEOUT_MS: Int = 500
    }

    object Safety {
        const val OBSTACLE_SLOW_M: Double = 0.6
        const val OBSTACLE_STOP_M: Double = 0.25
        const val OBSTACLE_RESUME_M: Double = 0.32
        const val CLIFF_RECOVERY_MAX_MPS: Double = 0.1
        const val CLIFF_RECOVERY_COMMAND_MAX_MPS: Double = 0.08
        const val TILT_STOP_DEG: Double = 30.0
        const val TILT_STOP_AFTER_MS: Int = 100
        const val TILT_CLEAR_DEG: Double = 10.0
        const val CLEAR_AFTER_MS: Int = 1000
        const val DRIVE_POWER_RESTORE_MS: Int = 500
        const val STALL_OUTPUT: Double = 0.3
        const val STALL_SPEED_MPS: Double = 0.02
        const val STALL_AFTER_MS: Int = 500

        // wheel_ で始まる値は仮の値。P6b の実機で確かめて決め直す
        const val WHEEL_FAULT_AFTER_MS: Int = 200
        const val WHEEL_REVERSE_OUTPUT: Double = 0.3
        const val WHEEL_REVERSE_MPS: Double = 0.05
        const val WHEEL_STOP_WAIT_MS: Int = 1000
        const val WHEEL_STOPPED_MPS: Double = 0.05
        const val WHEEL_EXCESS_MPS: Double = 0.2
        const val WHEEL_BRAKE_FAULT_AFTER_MS: Int = 1000
        const val WHEEL_BRAKE_SETTLED_AFTER_MS: Int = 100
        const val RANGE_STALE_MS: Int = 150
        const val IMU_STALE_MS: Int = 100
        const val ENV_STALE_MS: Int = 5000
        const val HARDWARE_WATCHDOG_NOMINAL_MS: Int = 150
        const val HARDWARE_WATCHDOG_MAX_MS: Int = 200
        const val BATTERY_STALE_MS: Int = 1000
    }

    object Battery {
        const val AVERAGE_MS: Int = 1000
        const val LOW_V: Double = 7.0
        const val CRITICAL_V: Double = 6.8
        const val SHUTDOWN_V: Double = 6.4
    }

    object Pairing {
        const val OPEN_MS: Int = 600000
        const val MAX_FAILURES: Int = 5
    }

    object ControlLease {
        const val RELEASE_AFTER_DISCONNECT_MS: Int = 10000
    }

    object Patrol {
        const val MAX_WAYPOINTS: Int = 8
        const val MARKER_ID_MIN: Int = 0
        const val MARKER_ID_MAX: Int = 49
        const val MARKER_SIDE_M: Double = 0.1
        const val SEARCH_TIMEOUT_MS: Int = 30000
        const val BLOCKED_TIMEOUT_MS: Int = 10000
        const val APPROACH_TIMEOUT_MS: Int = 90000
        const val MARKER_LOST_MS: Int = 1000
        const val RETURN_TIMEOUT_MS: Int = 480000
        const val ARRIVE_DISTANCE_M: Double = 0.53
        const val ARRIVE_BEARING_DEG: Double = 5.0
        const val NAME_MAX_CHARS: Int = 20
        const val RUNS_PAGE_MAX: Int = 50
    }

    object Action {
        const val DURATION_MIN_MS: Int = 100
        const val DURATION_MAX_MS: Int = 30000
        const val TIME_STEP_MS: Int = 50
        const val MAX_POINTS_PER_TRACK: Int = 200
        const val ID_MAX_CHARS: Int = 64
        const val NAME_MAX_CHARS: Int = 20
        const val LINEAR_MAX_MPS: Double = 0.2
        const val BACKWARD_MAX_MPS: Double = 0.15
        const val ANGULAR_MAX_RPS: Double = 1.0
        const val INTERPOLATION_TOLERANCE_DEG: Double = 0.001
        const val CUSTOM_MAX_COUNT: Int = 20
        const val CONTROLLER_SILENT_MS: Int = 2000
    }

    object Video {
        const val WIDTH_PX: Int = 640
        const val HEIGHT_PX: Int = 480
        const val FPS: Int = 15
        const val MAX_FRAME_BYTES: Int = 262144
        const val MAX_WIDTH_PX: Int = 1280
        const val MAX_HEIGHT_PX: Int = 960
        const val STALE_AFTER_MS: Int = 1000
        const val SEND_TIMEOUT_MS: Int = 3000
        const val SEND_BUFFER_BYTES: Int = 131072
    }
}

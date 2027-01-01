"""tools/gen.py が protocol/constants.json から作る。手で直さない。"""

from typing import Final


class Protocol:
    VERSION: Final[int] = 1
    PORT: Final[int] = 8080
    WS_MAX_MESSAGE_BYTES: Final[int] = 65536
    WS_MAX_CLIENTS: Final[int] = 5
    WS_MOTION_MAX_PER_S: Final[int] = 40
    IPC_MAX_MESSAGE_BYTES: Final[int] = 1048576
    PING_INTERVAL_MS: Final[int] = 1000
    APP_DISCONNECT_AFTER_MS: Final[int] = 3000
    ROBOT_DISCONNECT_AFTER_MS: Final[int] = 5000
    IDEMPOTENCY_TTL_MS: Final[int] = 300000
    IDEMPOTENCY_MAX_ENTRIES: Final[int] = 256
    STATUS_HZ: Final[int] = 5
    WS_CLOSE_UNAUTHORIZED: Final[int] = 4401
    WS_CLOSE_VERSION_MISMATCH: Final[int] = 4409
    WS_CLOSE_MESSAGE_TOO_BIG: Final[int] = 4413
    VIDEO_HEADER_BYTES: Final[int] = 16
    WS_CLOSE_IDLE: Final[int] = 4408
    WS_CLOSE_TOO_MANY_CLIENTS: Final[int] = 4429
    HTTP_MAX_BODY_BYTES: Final[int] = 65536


class Ipc:
    RECONNECT_INTERVAL_MS: Final[int] = 200
    TELEMETRY_HZ: Final[int] = 20
    SAFETY_HZ: Final[int] = 5
    STATE_HZ: Final[int] = 5
    PEER_TIMEOUT_MS: Final[int] = 600
    ESTOP_RESULT_TIMEOUT_MS: Final[int] = 200
    BEHAVIOR_RESULT_TIMEOUT_MS: Final[int] = 1500
    STORE_RESULT_TIMEOUT_MS: Final[int] = 5000
    EVENT_QUEUE_MAX: Final[int] = 100


class Drive:
    PERIOD_MS: Final[int] = 100
    MIN_INTERVAL_MS: Final[int] = 50
    TTL_MAX_MS: Final[int] = 300
    FIRST_COMMAND_TIMEOUT_MS: Final[int] = 1000
    FORWARD_MAX_MPS: Final[float] = 0.5
    FORWARD_DEFAULT_MPS: Final[float] = 0.3
    BACKWARD_MAX_MPS: Final[float] = 0.15
    ANGULAR_MAX_RPS: Final[float] = 1.5
    ANGULAR_DEFAULT_RPS: Final[float] = 1.0
    ACCEL_MPS2: Final[float] = 0.5
    DECEL_MPS2: Final[float] = 1.0
    EMERGENCY_DECEL_MPS2: Final[float] = 2.0
    STOP_WAIT_MS: Final[int] = 1000
    STOP_SPEED_MPS: Final[float] = 0.02


class Head:
    PAN_MIN_DEG: Final[float] = -80.0
    PAN_MAX_DEG: Final[float] = 80.0
    TILT_MIN_DEG: Final[float] = -20.0
    TILT_MAX_DEG: Final[float] = 45.0
    MAX_DPS: Final[float] = 120.0
    SETTLE_MS: Final[int] = 500


class ControlLoop:
    PERIOD_MS: Final[int] = 20
    MAX_CONSECUTIVE_OVERRUNS: Final[int] = 5
    BEHAVIOR_BEAT_INTERVAL_MS: Final[int] = 100
    BEHAVIOR_BEAT_TIMEOUT_MS: Final[int] = 300
    API_BEAT_INTERVAL_MS: Final[int] = 100
    API_BEAT_TIMEOUT_MS: Final[int] = 500


class Safety:
    OBSTACLE_SLOW_M: Final[float] = 0.6
    OBSTACLE_STOP_M: Final[float] = 0.25
    OBSTACLE_RESUME_M: Final[float] = 0.32
    CLIFF_RECOVERY_MAX_MPS: Final[float] = 0.1
    CLIFF_RECOVERY_COMMAND_MAX_MPS: Final[float] = 0.08
    TILT_STOP_DEG: Final[float] = 30.0
    TILT_STOP_AFTER_MS: Final[int] = 100
    TILT_CLEAR_DEG: Final[float] = 10.0
    CLEAR_AFTER_MS: Final[int] = 1000
    DRIVE_POWER_RESTORE_MS: Final[int] = 500
    STALL_OUTPUT: Final[float] = 0.3
    STALL_SPEED_MPS: Final[float] = 0.02
    STALL_AFTER_MS: Final[int] = 500
    # wheel_ で始まる値は仮の値。P6b の実機で確かめて決め直す
    WHEEL_FAULT_AFTER_MS: Final[int] = 200
    WHEEL_REVERSE_OUTPUT: Final[float] = 0.3
    WHEEL_REVERSE_MPS: Final[float] = 0.05
    WHEEL_STOP_WAIT_MS: Final[int] = 1000
    WHEEL_STOPPED_MPS: Final[float] = 0.05
    WHEEL_EXCESS_MPS: Final[float] = 0.2
    WHEEL_BRAKE_FAULT_AFTER_MS: Final[int] = 1000
    WHEEL_BRAKE_SETTLED_AFTER_MS: Final[int] = 100
    RANGE_STALE_MS: Final[int] = 150
    IMU_STALE_MS: Final[int] = 100
    ENV_STALE_MS: Final[int] = 5000
    HARDWARE_WATCHDOG_NOMINAL_MS: Final[int] = 150
    HARDWARE_WATCHDOG_MAX_MS: Final[int] = 200
    BATTERY_STALE_MS: Final[int] = 1000


class Battery:
    AVERAGE_MS: Final[int] = 1000
    LOW_V: Final[float] = 7.0
    CRITICAL_V: Final[float] = 6.8
    SHUTDOWN_V: Final[float] = 6.4


class Pairing:
    OPEN_MS: Final[int] = 600000
    MAX_FAILURES: Final[int] = 5


class ControlLease:
    RELEASE_AFTER_DISCONNECT_MS: Final[int] = 10000


class Patrol:
    MAX_WAYPOINTS: Final[int] = 8
    MARKER_ID_MIN: Final[int] = 0
    MARKER_ID_MAX: Final[int] = 49
    MARKER_SIDE_M: Final[float] = 0.1
    SEARCH_TIMEOUT_MS: Final[int] = 30000
    BLOCKED_TIMEOUT_MS: Final[int] = 10000
    APPROACH_TIMEOUT_MS: Final[int] = 90000
    MARKER_LOST_MS: Final[int] = 1000
    RETURN_TIMEOUT_MS: Final[int] = 480000
    ARRIVE_DISTANCE_M: Final[float] = 0.53
    ARRIVE_BEARING_DEG: Final[float] = 5.0
    NAME_MAX_CHARS: Final[int] = 20
    RUNS_PAGE_MAX: Final[int] = 50


class Action:
    DURATION_MIN_MS: Final[int] = 100
    DURATION_MAX_MS: Final[int] = 30000
    TIME_STEP_MS: Final[int] = 50
    MAX_POINTS_PER_TRACK: Final[int] = 200
    ID_MAX_CHARS: Final[int] = 64
    NAME_MAX_CHARS: Final[int] = 20
    LINEAR_MAX_MPS: Final[float] = 0.2
    BACKWARD_MAX_MPS: Final[float] = 0.15
    ANGULAR_MAX_RPS: Final[float] = 1.0
    INTERPOLATION_TOLERANCE_DEG: Final[float] = 0.001
    CUSTOM_MAX_COUNT: Final[int] = 20
    CONTROLLER_SILENT_MS: Final[int] = 2000


class Video:
    WIDTH_PX: Final[int] = 640
    HEIGHT_PX: Final[int] = 480
    FPS: Final[int] = 15
    MAX_FRAME_BYTES: Final[int] = 262144
    MAX_WIDTH_PX: Final[int] = 1280
    MAX_HEIGHT_PX: Final[int] = 960
    STALE_AFTER_MS: Final[int] = 1000
    SEND_TIMEOUT_MS: Final[int] = 3000
    SEND_BUFFER_BYTES: Final[int] = 131072

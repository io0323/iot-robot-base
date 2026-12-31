package com.io.iot.robot.base.domain.robot

enum class Mode { BOOT, IDLE, MANUAL, PATROL, ACTION, UNKNOWN }

enum class SafetyState { OK, SAFE_STOP, E_STOP, UNKNOWN }

enum class Controller { SELF, OTHER, NONE }

enum class BatteryLevel { NORMAL, LOW, CRITICAL, UNKNOWN }

enum class StopReason {
    COMM_LOST,
    CLIFF,
    TILT,
    BEHAVIOR_LOST,
    LOW_BATTERY,
    SENSOR_FAULT,
    RESTARTED,
    APP_ESTOP,
    DRIVE_POWER_OFF,
    API_LOST,
    UNKNOWN,
}

data class Allow(
    val forward: Boolean,
    val backward: Boolean,
    val rotate: Boolean,
    val limitMps: Double,
)

enum class CliffPosition(
    val isFront: Boolean,
) {
    FRONT_LEFT(true),
    FRONT_RIGHT(true),
    REAR_LEFT(false),
    REAR_RIGHT(false),
}

enum class PatrolPhase { OUTBOUND, RETURNING, UNKNOWN }

data class PatrolProgress(
    val runId: String,
    val phase: PatrolPhase,
    val index: Int,
    val total: Int,
    val waypointName: String,
)

data class RobotStatus(
    val mode: Mode,
    val safety: SafetyState,
    val reasons: Set<StopReason>,
    val allow: Allow,
    val batteryLevel: BatteryLevel,
    /** 分からなければ null。0 と区別する。 */
    val batteryVolts: Double?,
    val headPanDeg: Double?,
    val headTiltDeg: Double?,
    val controller: Controller,
    val patrol: PatrolProgress?,
    val maxLinearMps: Double,
    /** 今、床を検出できない位置。本体が伝えなければ空。 */
    val cliffs: Set<CliffPosition> = emptySet(),
)

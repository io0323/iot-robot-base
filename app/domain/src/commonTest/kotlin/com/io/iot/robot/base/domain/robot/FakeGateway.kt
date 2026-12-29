package com.io.iot.robot.base.domain.robot

import com.io.iot.robot.base.domain.drive.DriveCommand
import com.io.iot.robot.base.domain.drive.HeadCommand
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow

class FakeGateway(
    private val nowMs: () -> Long = { 0 },
) : RobotGateway {
    override val connection = MutableStateFlow<ConnectionState>(ConnectionState.Connected(null))
    override val status = MutableStateFlow<RobotStatus?>(robotStatus())
    override val events: Flow<RobotEvent> = emptyFlow()
    override val video: Flow<VideoFrame> = emptyFlow()

    val drives = mutableListOf<Pair<Long, DriveCommand>>()
    val heads = mutableListOf<Pair<Long, HeadCommand>>()
    val requests = mutableListOf<Pair<Long, RobotRequest>>()
    var answer: suspend (RobotRequest) -> Result<Unit> = { Result.success(Unit) }

    override suspend fun connect(robot: PairedRobot) = Unit

    override suspend fun disconnect() = Unit

    override fun drive(command: DriveCommand) {
        drives += nowMs() to command
    }

    override fun head(command: HeadCommand) {
        heads += nowMs() to command
    }

    override suspend fun request(request: RobotRequest): Result<Unit> {
        requests += nowMs() to request
        return answer(request)
    }
}

fun robotStatus(
    mode: Mode = Mode.IDLE,
    safety: SafetyState = SafetyState.OK,
    reasons: Set<StopReason> = emptySet(),
    controller: Controller = Controller.NONE,
) = RobotStatus(
    mode = mode,
    safety = safety,
    reasons = reasons,
    allow = Allow(forward = true, backward = true, rotate = true, limitMps = 0.3),
    batteryLevel = BatteryLevel.NORMAL,
    batteryVolts = 7.8,
    headPanDeg = 0.0,
    headTiltDeg = 0.0,
    controller = controller,
    patrol = null,
    maxLinearMps = 0.3,
)

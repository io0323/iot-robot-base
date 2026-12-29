package com.io.iot.robot.base.domain.robot

import com.io.iot.robot.base.domain.drive.DriveCommand
import com.io.iot.robot.base.domain.drive.HeadCommand
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

enum class ConnectionError { UNAUTHORIZED, PROTOCOL_MISMATCH, UNREACHABLE }

sealed interface ConnectionState {
    data object Disconnected : ConnectionState

    data object Connecting : ConnectionState

    data class Connected(
        val roundTripMs: Int?,
    ) : ConnectionState

    data class Reconnecting(
        val attempt: Int,
    ) : ConnectionState

    data class Failed(
        val cause: ConnectionError,
    ) : ConnectionState
}

data class PairedRobot(
    val robotId: String,
    val name: String,
    val host: String,
    val port: Int,
)

data class RobotEvent(
    val atMs: Long,
    val kind: String,
    val code: String?,
    val detail: String?,
)

class VideoFrame(
    val sequence: Long,
    val capturedAtMs: Long,
    val jpeg: ByteArray,
)

sealed interface RobotRequest {
    val requestId: String

    data class AcquireControl(
        override val requestId: String,
    ) : RobotRequest

    data class ReleaseControl(
        override val requestId: String,
    ) : RobotRequest

    data class StartMode(
        override val requestId: String,
        val mode: Mode,
        val actionId: String? = null,
    ) : RobotRequest

    data class StopMode(
        override val requestId: String,
    ) : RobotRequest

    data class EmergencyStop(
        override val requestId: String,
    ) : RobotRequest

    data class AcknowledgeStop(
        override val requestId: String,
        val reasons: Set<StopReason>,
    ) : RobotRequest

    data class ReleaseEmergencyStop(
        override val requestId: String,
    ) : RobotRequest
}

interface RobotGateway {
    val connection: StateFlow<ConnectionState>
    val status: StateFlow<RobotStatus?>
    val events: Flow<RobotEvent>
    val video: Flow<VideoFrame>

    suspend fun connect(robot: PairedRobot)

    suspend fun disconnect()

    fun drive(command: DriveCommand)

    fun head(command: HeadCommand)

    suspend fun request(request: RobotRequest): Result<Unit>
}

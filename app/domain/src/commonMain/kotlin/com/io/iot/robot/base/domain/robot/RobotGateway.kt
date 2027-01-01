package com.io.iot.robot.base.domain.robot

import com.io.iot.robot.base.domain.drive.DriveCommand
import com.io.iot.robot.base.domain.drive.HeadCommand
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** 自動ではつなぎ直さない失敗。 */
enum class ConnectionError {
    UNAUTHORIZED,
    PROTOCOL_MISMATCH,
    TOO_MANY_CLIENTS,
    ADDRESS_NOT_ALLOWED,
    SECRET_UNREADABLE,
    NOT_SUPPORTED,
}

sealed interface ConnectionState {
    data object Disconnected : ConnectionState

    data object Connecting : ConnectionState

    /** 接続し、最初の status を受け取った。操作してよいのは、この状態のときだけ。 */
    data class Connected(
        val roundTripMs: Int?,
        /** 電池が少ないため、本体がまもなく電源を切る。 */
        val poweringOff: Boolean = false,
    ) : ConnectionState

    data class Reconnecting(
        val attempt: Int,
        /** 本体が電源を切ると知らせた後に切れた。通信の異常として見せない。 */
        val poweredOff: Boolean = false,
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

/** 映像の1枚。 */
class VideoFrame(
    /** 1つの接続の中では、増えるだけ。 */
    val sequence: Long,
    /** 本体の時計での時刻。端末の時計とは合っているとは限らないので、差を遅延として見せない。 */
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
        /** 巡回で、画面に出ているルートの版。 */
        val routeRevision: Int? = null,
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

    /** 集めている間だけ、映像の接続を張る。見ない間は集めない（OQ-33）。 */
    val video: Flow<VideoFrame>

    suspend fun connect(robot: PairedRobot)

    suspend fun disconnect()

    fun drive(command: DriveCommand)

    fun head(command: HeadCommand)

    suspend fun request(request: RobotRequest): Result<Unit>
}

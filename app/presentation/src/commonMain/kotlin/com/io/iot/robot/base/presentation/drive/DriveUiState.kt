package com.io.iot.robot.base.presentation.drive

import com.io.iot.robot.base.domain.drive.StickInput
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotStatus
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.presentation.common.StopAction
import com.io.iot.robot.base.presentation.common.text

enum class DrivePhase { IDLE, STARTING, DRIVING }

data class DriveUiState(
    val connection: ConnectionState = ConnectionState.Disconnected,
    val status: RobotStatus? = null,
    val phase: DrivePhase = DrivePhase.IDLE,
    val sticksReleased: Boolean = true,
    /** 「確認しました」か「解除する」の応答を待っている。 */
    val answering: Boolean = false,
    /** 未表示の案内。閉じるか、次の操作で消す。 */
    val notice: RobotError? = null,
) {
    /** false の間は、status が古い。前の値として灰色で見せる。 */
    val fresh: Boolean get() = connection is ConnectionState.Connected && status != null

    /** E_STOP の理由を先に並べる。 */
    val reasons: List<StopReason>
        get() =
            status
                ?.reasons
                .orEmpty()
                .sortedBy { if (it.text.action == StopAction.RELEASE) 0 else 1 }

    /** 前後とも段差を示していると、確認した後もどの方向にも動けない。 */
    val noFloor: Boolean
        get() = status?.run { safety == SafetyState.OK && !allow.forward && !allow.backward && !allow.rotate } == true

    /** 停止中に、前後とも床がない。確認する前に、床へ置き直す必要がある。 */
    val liftedWhileStopped: Boolean
        get() =
            status?.run {
                StopReason.CLIFF in reasons && cliffs.any { it.isFront } && cliffs.any { !it.isFront }
            } == true

    val readyToStart: Boolean
        get() =
            fresh && phase == DrivePhase.IDLE && !answering && status?.safety == SafetyState.OK &&
                status.mode == Mode.IDLE && !noFloor

    val canStart: Boolean get() = readyToStart && sticksReleased

    val otherControls: Boolean get() = fresh && status?.controller == Controller.OTHER
}

sealed interface DriveIntent {
    data object Start : DriveIntent

    data object End : DriveIntent

    data class MoveDrive(
        val input: StickInput,
        val touching: Boolean,
    ) : DriveIntent

    data class MoveHead(
        val input: StickInput,
        val touching: Boolean,
    ) : DriveIntent

    /** shown は、押した時に画面へ出していた理由。 */
    data class Acknowledge(
        val shown: Set<StopReason>,
    ) : DriveIntent

    data object Release : DriveIntent

    data object DismissNotice : DriveIntent
}

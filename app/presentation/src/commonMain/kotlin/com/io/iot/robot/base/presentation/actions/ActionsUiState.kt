package com.io.iot.robot.base.presentation.actions

import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionDraft
import com.io.iot.robot.base.domain.action.ActionEnding
import com.io.iot.robot.base.domain.action.SavedAction
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotStatus
import com.io.iot.robot.base.domain.robot.SafetyState

/** 同じエラーでも、何をしようとしたかで、次にできることが変わる。 */
enum class ActionOperation { LIST, PLAY, STOP, SAVE, DELETE, DRAFT }

data class ActionFailure(
    val operation: ActionOperation,
    val error: RobotError,
)

data class EndedAction(
    val name: String,
    val ending: ActionEnding,
)

/** 一覧の1件。本体にあるもの、端末の下書きだけのもの、両方のものがある。 */
data class ActionItem(
    val saved: SavedAction?,
    /** 本体と違う編集だけを持つ。 */
    val draft: ActionDraft?,
) {
    /** 編集の続きに使う定義。 */
    val definition: ActionDefinition get() = checkNotNull(draft?.definition ?: saved?.definition)
    val builtin: Boolean get() = saved?.builtin == true
}

data class ActionsUiState(
    val connection: ConnectionState = ConnectionState.Disconnected,
    val status: RobotStatus? = null,
    val loading: Boolean = false,
    val items: List<ActionItem> = emptyList(),
    /** このアプリが読めない定義の件数。 */
    val unreadable: Int = 0,
    /** この端末で始めた再生の名前。 */
    val playing: String? = null,
    val starting: Boolean = false,
    val ended: EndedAction? = null,
    val failure: ActionFailure? = null,
    /** 消してよいかを、人に確かめている id。 */
    val confirmingDelete: String? = null,
    val deleting: Boolean = false,
) {
    val fresh: Boolean get() = connection is ConnectionState.Connected && status != null

    /** 本体が再生中か、この端末が始めようとしている。 */
    val active: Boolean get() = playing != null || (fresh && status?.mode == Mode.ACTION)

    /** 始める要求の応答が届かなくても、操縦権を持っていれば止められる。 */
    val canStop: Boolean get() = playing != null || (active && status?.controller == Controller.SELF)

    val canPlay: Boolean
        get() = fresh && !active && !deleting && status?.safety == SafetyState.OK && status.mode == Mode.IDLE
}

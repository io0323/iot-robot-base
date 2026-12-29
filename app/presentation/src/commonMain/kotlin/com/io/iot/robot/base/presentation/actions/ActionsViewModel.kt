package com.io.iot.robot.base.presentation.actions

import com.io.iot.robot.base.domain.action.ActionApi
import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionDraft
import com.io.iot.robot.base.domain.action.ActionDraftStore
import com.io.iot.robot.base.domain.action.ActionEnding
import com.io.iot.robot.base.domain.action.ActionList
import com.io.iot.robot.base.domain.action.endingOf
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.ControlledRequestUseCase
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotGateway
import com.io.iot.robot.base.domain.robot.robotError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** アクションの一覧と再生。 */
class ActionsViewModel(
    private val gateway: RobotGateway,
    private val requests: ControlledRequestUseCase,
    private val api: ActionApi,
    private val drafts: ActionDraftStore,
    private val scope: CoroutineScope,
) {
    private val local = MutableStateFlow(ActionsUiState())
    private val list = MutableStateFlow(ActionList(emptyList()))
    private val savedDrafts = MutableStateFlow(emptyList<ActionDraft>())
    val state: StateFlow<ActionsUiState> =
        combine(
            local,
            list,
            savedDrafts,
            gateway.connection,
            gateway.status,
        ) { state, list, drafts, connection, status ->
            state.copy(
                connection = connection,
                status = status,
                items = merge(list, drafts),
                unreadable = list.unreadable,
            )
        }.stateIn(scope, SharingStarted.Eagerly, ActionsUiState())

    private var robot: PairedRobot? = null
    private var draftWatch: Job? = null
    private var loading: Job? = null
    private var playing: Job? = null

    /** つなぐ機体が変わった。前の機体の一覧を見せない。 */
    fun connect(robot: PairedRobot) {
        this.robot = robot
        local.value = ActionsUiState()
        list.value = ActionList(emptyList())
        savedDrafts.value = emptyList()
        draftWatch?.cancel()
        draftWatch = scope.launch { drafts.drafts(robot.robotId).collect { savedDrafts.value = it } }
    }

    fun refresh() {
        val robot = robot ?: return
        loading?.cancel()
        local.update { it.copy(loading = true) }
        loading =
            scope.launch {
                val loaded = api.list(robot)
                loaded.onSuccess { list.value = it }
                local.update {
                    // ほかの操作の失敗は、読み直しただけでは消さない
                    val others = it.failure?.takeIf { failure -> failure.operation != ActionOperation.LIST }
                    val failure = loaded.robotError?.let { error -> ActionFailure(ActionOperation.LIST, error) }
                    it.copy(loading = false, failure = failure ?: others)
                }
            }
    }

    fun play(definition: ActionDefinition) {
        // 表示の更新を待たず、今の値で判断する
        val now = local.value.copy(connection = gateway.connection.value, status = gateway.status.value)
        if (!now.canPlay) {
            return
        }
        local.update {
            it.copy(playing = definition.name, starting = true, ended = null, failure = null, confirmingDelete = null)
        }
        playing =
            scope.launch {
                var ending: ActionEnding? = ActionEnding.CANCELLED
                try {
                    ending = playUntilEnded(definition.id)
                } finally {
                    val ended = ending?.let { EndedAction(definition.name, it) }
                    local.update { it.copy(playing = null, starting = false, ended = ended) }
                }
            }
    }

    /** 「止める」。操縦権は持ったままにし、続けて再生できるようにする。 */
    fun stop() {
        scope.launch {
            if (local.value.starting) {
                // まだ始まっていないかもしれない。始める側も取り消す
                requests.finish(stopMode = interrupt())
            } else {
                requests.stopMode().robotError?.let { fail(ActionOperation.STOP, it) }
            }
        }
    }

    /** 端末の側の再生を終える。本体へ終了を伝える必要があれば true。 */
    suspend fun interrupt(): Boolean {
        val job = playing
        playing = null
        val active = job?.isActive == true
        job?.cancelAndJoin()
        // 応答が届かなかった再生も、画面を離れたら止める
        val status = gateway.status.value
        return active || (status?.mode == Mode.ACTION && status.controller == Controller.SELF)
    }

    fun askDelete(id: String?) = local.update { it.copy(confirmingDelete = id, failure = null) }

    /** 本体の定義と、端末の下書きの両方を消す。 */
    fun delete(item: ActionItem) {
        val robot = robot ?: return
        if (local.value.deleting || item.builtin) {
            return
        }
        local.update { it.copy(deleting = true, failure = null) }
        scope.launch {
            try {
                val id = item.definition.id
                val deleted = if (item.saved == null) Result.success(Unit) else api.delete(robot, id)
                // ほかの端末が先に消していても、消えたことに変わりはない
                if (deleted.isSuccess || deleted.robotError == RobotError.NOT_FOUND) {
                    list.update { list -> list.copy(actions = list.actions.filterNot { it.definition.id == id }) }
                    drafts.remove(robot.robotId, id).robotError?.let { fail(ActionOperation.DRAFT, it) }
                } else {
                    fail(ActionOperation.DELETE, checkNotNull(deleted.robotError))
                }
            } finally {
                local.update { it.copy(deleting = false, confirmingDelete = null) }
            }
        }
    }

    fun dismiss() = local.update { it.copy(ended = null, failure = null) }

    private fun fail(
        operation: ActionOperation,
        error: RobotError,
    ) = local.update { it.copy(failure = ActionFailure(operation, error)) }

    /** 終わり方を返す。始められなかったら null。 */
    private suspend fun playUntilEnded(actionId: String): ActionEnding? =
        coroutineScope {
            val notified = MutableStateFlow<ActionEnding?>(null)
            // 短い再生では、開始の応答より先に終わりの知らせが届きうる
            val listening =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    gateway.events.collect { event -> event.endingOf(actionId)?.let { notified.value = it } }
                }
            try {
                val started = requests.startAction(actionId)
                if (started.isFailure) {
                    started.robotError?.let { fail(ActionOperation.PLAY, it) }
                    return@coroutineScope null
                }
                local.update { it.copy(starting = false) }
                // 開始の応答より遅れて、ACTION の status が届く
                withTimeoutOrNull(MODE_WAIT_MS) { awaitMode(notified) { it == Mode.ACTION } }
                awaitMode { it != Mode.ACTION }
                if (gateway.connection.value !is ConnectionState.Connected) {
                    ActionEnding.DISCONNECTED
                } else {
                    // 知らせは捨てられることがあるので、いつまでも待たない
                    withTimeoutOrNull(ENDING_WAIT_MS) { notified.filterNotNull().first() } ?: ActionEnding.UNKNOWN
                }
            } finally {
                listening.cancel()
            }
        }

    private suspend fun awaitMode(
        notified: StateFlow<ActionEnding?> = MutableStateFlow(null),
        accept: (Mode?) -> Boolean,
    ) {
        combine(gateway.connection, gateway.status, notified) { connection, status, ending ->
            connection !is ConnectionState.Connected || ending != null || accept(status?.mode)
        }.first { it }
    }

    private companion object {
        const val MODE_WAIT_MS = 1000L
        const val ENDING_WAIT_MS = 1000L
    }
}

/** 本体と同じ内容になった下書きは、保存していない変更として見せない。 */
private fun merge(
    list: ActionList,
    drafts: List<ActionDraft>,
): List<ActionItem> {
    val byId = drafts.associateBy { it.definition.id }
    val saved =
        list.actions.map { action ->
            ActionItem(action, byId[action.definition.id]?.takeIf { it.definition != action.definition })
        }
    val savedIds = list.actions.mapTo(mutableSetOf()) { it.definition.id }
    return saved + drafts.filter { it.definition.id !in savedIds }.map { ActionItem(saved = null, draft = it) }
}

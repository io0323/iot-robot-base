package com.io.iot.robot.base.presentation.app

import com.io.iot.robot.base.domain.action.ActionApi
import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionDraftStore
import com.io.iot.robot.base.domain.action.duplicate
import com.io.iot.robot.base.domain.pairing.PairRobotUseCase
import com.io.iot.robot.base.domain.pairing.PairedRobotStore
import com.io.iot.robot.base.domain.pairing.PairingApi
import com.io.iot.robot.base.domain.pairing.RobotDiscovery
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.pairing.UnpairRobotUseCase
import com.io.iot.robot.base.domain.patrol.HistoryApi
import com.io.iot.robot.base.domain.patrol.HistoryStore
import com.io.iot.robot.base.domain.patrol.HistoryUseCase
import com.io.iot.robot.base.domain.patrol.RouteApi
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.ControlledRequestUseCase
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RequestIds
import com.io.iot.robot.base.domain.robot.RobotGateway
import com.io.iot.robot.base.domain.safety.EmergencyStopState
import com.io.iot.robot.base.domain.safety.EmergencyStopUseCase
import com.io.iot.robot.base.domain.settings.DriveSettingsStore
import com.io.iot.robot.base.presentation.actions.ActionItem
import com.io.iot.robot.base.presentation.actions.ActionsViewModel
import com.io.iot.robot.base.presentation.common.RobotTab
import com.io.iot.robot.base.presentation.connect.ConnectViewModel
import com.io.iot.robot.base.presentation.drive.DriveViewModel
import com.io.iot.robot.base.presentation.drive.VideoViewModel
import com.io.iot.robot.base.presentation.edit.EditViewModel
import com.io.iot.robot.base.presentation.history.HistoryViewModel
import com.io.iot.robot.base.presentation.pairing.PairingViewModel
import com.io.iot.robot.base.presentation.patrol.PatrolViewModel
import com.io.iot.robot.base.presentation.patrol.RouteViewModel
import com.io.iot.robot.base.presentation.settings.SettingsViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class Screen { CONNECT, PAIRING, DRIVE, PATROL, ACTIONS, ACTION_EDIT, HISTORY, SETTINGS }

data class AppUiState(
    val screen: Screen = Screen.CONNECT,
    /** 今つないでいる機体。つなぎ直している間も残す。null でない間は、どの画面にも緊急停止を出す。 */
    val robot: PairedRobot? = null,
    /** 緊急停止が届いていない間に、切断しようとした。どちらにするかを人に選ばせている。 */
    val confirmingDisconnect: Boolean = false,
)

/** 画面が使う部品。実装は、組み立てる側（androidApp）が渡す。 */
class AppDependencies(
    val gateway: RobotGateway,
    val pairingApi: PairingApi,
    val robots: PairedRobotStore,
    val tokens: TokenStore,
    val settings: DriveSettingsStore,
    val actions: ActionApi,
    val drafts: ActionDraftStore,
    val route: RouteApi,
    val history: HistoryApi,
    val historyStore: HistoryStore,
    val discovery: RobotDiscovery,
    val ids: RequestIds,
    val deviceName: String,
    val version: String,
    /** アプリ全体の、1つのスレッドで動く scope。画面を移っても、緊急停止の再送を止めないため。 */
    val scope: CoroutineScope,
)

class AppViewModel(
    dependencies: AppDependencies,
) {
    private val scope = dependencies.scope
    private val gateway = dependencies.gateway
    private val ids = dependencies.ids
    private val _state = MutableStateFlow(AppUiState())
    val state: StateFlow<AppUiState> = _state.asStateFlow()
    val version = dependencies.version

    private val requests = ControlledRequestUseCase(gateway, dependencies.ids)
    private var disconnectAnswer: CompletableDeferred<Boolean>? = null
    private var connecting: Job? = null

    /** 画面が前に出たと知らされるまでは、映像を受け取らない。 */
    private val foreground = MutableStateFlow(false)

    val emergencyStop = EmergencyStopUseCase(gateway, dependencies.ids, scope)
    val drive =
        DriveViewModel(
            gateway = gateway,
            requests = requests,
            settings = dependencies.settings,
            scope = scope,
        )
    val video = VideoViewModel(gateway)
    val actions =
        ActionsViewModel(
            gateway = gateway,
            requests = requests,
            api = dependencies.actions,
            drafts = dependencies.drafts,
            scope = scope,
        )
    val edit =
        EditViewModel(
            api = dependencies.actions,
            drafts = dependencies.drafts,
            ids = ids,
            scope = scope,
            onClosed = {
                _state.update { if (it.screen == Screen.ACTION_EDIT) it.copy(screen = Screen.ACTIONS) else it }
                actions.refresh()
            },
        )
    val route =
        RouteViewModel(
            api = dependencies.route,
            actions = dependencies.actions,
            ids = ids,
            scope = scope,
        )
    val history =
        HistoryViewModel(
            useCase = HistoryUseCase(dependencies.history, dependencies.historyStore),
            store = dependencies.historyStore,
            scope = scope,
        )
    val patrol =
        PatrolViewModel(
            gateway = gateway,
            requests = requests,
            route = route,
            history = dependencies.history,
            scope = scope,
            onEnded = {
                // 操縦中に写真を読むと、操縦の指令が遅れうる。ほかの画面では、履歴を開いたときに取り込む
                val now = _state.value
                if (now.robot != null && now.screen in SYNC_SCREENS) history.sync(now.robot)
            },
        )
    val connect =
        ConnectViewModel(
            api = dependencies.pairingApi,
            robots = dependencies.robots,
            discovery = dependencies.discovery,
            scope = scope,
            onOpen = ::open,
            onUnpaired = { openPairing(unpaired = true) },
        )
    val pairing =
        PairingViewModel(
            pair =
                PairRobotUseCase(
                    dependencies.pairingApi,
                    dependencies.robots,
                    dependencies.tokens,
                    dependencies.deviceName,
                ),
            scope = scope,
            // 登録の途中で画面を離れていたら、勝手に開かない
            onPaired = { if (_state.value.screen == Screen.PAIRING) open(it) },
        )
    val settings =
        SettingsViewModel(
            settings = dependencies.settings,
            robots = dependencies.robots,
            unpair =
                UnpairRobotUseCase(
                    dependencies.pairingApi,
                    dependencies.robots,
                    dependencies.tokens,
                    dependencies.drafts,
                    dependencies.historyStore,
                ),
            scope = scope,
            beforeRemoving = {
                val removable = it.robotId != _state.value.robot?.robotId || disconnect()
                // 消した後に、取り込みの続きが書き戻さないようにする
                if (removable) history.cancelSync()
                removable
            },
        )

    init {
        scope.launch {
            combine(_state, foreground) { state, front ->
                state.robot?.robotId?.takeIf { front && state.screen == Screen.DRIVE }
            }.distinctUntilChanged().collectLatest { watched ->
                // 操縦の画面を前で開いている間だけ（OQ-33）。離れたら取り消され、接続が閉じて画像も消える
                if (watched != null) video.watch()
            }
        }
    }

    /** 緊急停止。操縦権の有無にも、ほかの処理にも関係なく、すぐ送る。 */
    fun stopNow() {
        emergencyStop()
        drive.halt()
    }

    fun openPairing(unpaired: Boolean = false) {
        pairing.reset(unpaired)
        _state.update { it.copy(screen = Screen.PAIRING) }
    }

    fun openSettings() {
        history.askDelete(false)
        moveTo(Screen.SETTINGS)
    }

    fun openTab(tab: RobotTab) {
        when (tab) {
            RobotTab.DRIVE -> {
                moveTo(Screen.DRIVE)
            }

            RobotTab.PATROL -> {
                moveTo(Screen.PATROL)
                route.refresh()
            }

            RobotTab.ACTIONS -> {
                moveTo(Screen.ACTIONS)
                actions.dismiss()
                actions.refresh()
            }

            RobotTab.HISTORY -> {
                moveTo(Screen.HISTORY)
                history.closeRun()
                _state.value.robot?.let(history::sync)
            }
        }
    }

    /** 画面を移る。操縦と再生は終え、操縦権を返す。巡回は続ける（OQ-31）。 */
    private fun moveTo(screen: Screen) {
        _state.update { it.copy(screen = screen) }
        scope.launch {
            endOperation()
            if (_state.value.screen !in SYNC_SCREENS) history.cancelSync()
        }
    }

    /** つながっていない機体の、取り込んである履歴を見る。 */
    fun openHistory(robot: PairedRobot) {
        history.show(robot)
        history.closeRun()
        _state.update { it.copy(screen = Screen.HISTORY) }
    }

    fun editAction(item: ActionItem) {
        val draft = item.draft
        val saved = item.saved
        when {
            item.builtin -> {}

            // 下書きの後に変わっていなければ、今の版の続きとして扱う
            draft == null || draft.base == saved?.definition -> {
                openEditor(item.definition, saved?.definition, saved?.revision)
            }

            // 最新の版を渡すと、下書きの後にほかの端末が加えた変更を、断られずに消してしまう
            else -> {
                openEditor(draft.definition, draft.base, draft.baseRevision)
            }
        }
    }

    /** 本体へ保存するまでは、端末の下書きだけに置く。 */
    fun duplicateAction(
        item: ActionItem,
        suffix: String,
    ) = openEditor(item.definition.duplicate(ids.next(), suffix), base = null, baseRevision = null)

    private fun openEditor(
        definition: ActionDefinition,
        base: ActionDefinition?,
        baseRevision: Int?,
    ) {
        val robot = _state.value.robot ?: return
        edit.open(robot, definition, base, baseRevision)
        moveTo(Screen.ACTION_EDIT)
    }

    fun back() {
        when (_state.value.screen) {
            Screen.CONNECT -> {}

            Screen.PAIRING -> {
                _state.update { it.copy(screen = Screen.CONNECT) }
            }

            Screen.SETTINGS -> {
                _state.update { it.copy(screen = if (it.robot == null) Screen.CONNECT else Screen.DRIVE) }
            }

            Screen.PATROL, Screen.ACTIONS -> {
                openTab(RobotTab.DRIVE)
            }

            Screen.HISTORY -> {
                when {
                    history.state.value.openedId != null -> history.closeRun()
                    _state.value.robot == null -> _state.update { it.copy(screen = Screen.CONNECT) }
                    else -> openTab(RobotTab.DRIVE)
                }
            }

            Screen.ACTION_EDIT -> {
                edit.requestClose()
            }

            Screen.DRIVE -> {
                leave()
            }
        }
    }

    /** 前面に出た。映像だけを戻し、操縦は始めない。 */
    fun onForeground() {
        foreground.value = true
    }

    /** 背面に回るか、画面が消えた。 */
    fun onBackground() {
        foreground.value = false
        scope.launch { endOperation() }
    }

    /** 操縦と再生を終え、操縦権を返す。先に止めてから返すため、両方をまとめて扱う。 */
    private suspend fun endOperation() {
        val driving = drive.interrupt()
        val playing = actions.interrupt()
        patrol.interrupt()
        // 前の操縦の後始末で、始まっている巡回を止めない
        val patrolling = gateway.status.value?.mode == Mode.PATROL
        requests.finish(stopMode = (driving || playing) && !patrolling)
    }

    private fun open(robot: PairedRobot) {
        _state.value = AppUiState(Screen.DRIVE, robot)
        actions.connect(robot)
        route.connect(robot)
        patrol.connect(robot)
        history.show(robot)
        connecting?.cancel()
        connecting =
            scope.launch {
                // 遅延の値が変わっただけでは、読み直さない
                gateway.connection.map { it is ConnectionState.Connected }.distinctUntilChanged().collect { connected ->
                    // つながる前に開いて読めなかった分と、切れている間にほかの端末が変えた分
                    if (connected && _state.value.screen == Screen.PATROL) route.refresh()
                }
            }
        scope.launch {
            history.cancelSync()
            gateway.connect(robot)
        }
    }

    private fun leave() {
        scope.launch {
            if (disconnect()) {
                _state.update { it.copy(screen = Screen.CONNECT) }
            }
        }
    }

    /** 切断の確かめに答える。true なら切断する。 */
    fun answerDisconnect(disconnect: Boolean) {
        disconnectAnswer?.complete(disconnect)
    }

    /** 切断しなかったら false。 */
    private suspend fun disconnect(): Boolean {
        endOperation()
        if (!mayDisconnect()) {
            return false
        }
        emergencyStop.cancel()
        connecting?.cancel()
        history.cancelSync()
        gateway.disconnect()
        _state.update { it.copy(robot = null) }
        return true
    }

    /**
     * 切断すると緊急停止を送れなくなるので、届くまでは人に選ばせる。
     *
     * 待つ間に届いたら案内を消す。切断はせず、もう一度押してもらう。
     */
    private suspend fun mayDisconnect(): Boolean {
        if (emergencyStop.state.value == EmergencyStopState.READY) {
            return true
        }
        if (disconnectAnswer != null) {
            return false
        }
        val answer = CompletableDeferred<Boolean>()
        disconnectAnswer = answer
        _state.update { it.copy(confirmingDisconnect = true) }
        val delivered =
            scope.launch {
                emergencyStop.state.first { it == EmergencyStopState.READY }
                answer.complete(false)
            }
        return try {
            answer.await()
        } finally {
            delivered.cancel()
            disconnectAnswer = null
            _state.update { it.copy(confirmingDisconnect = false) }
        }
    }

    private companion object {
        /** 履歴と写真を取り込む画面。 */
        val SYNC_SCREENS = setOf(Screen.PATROL, Screen.HISTORY)
    }
}

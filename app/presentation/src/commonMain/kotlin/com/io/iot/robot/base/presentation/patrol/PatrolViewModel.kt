package com.io.iot.robot.base.presentation.patrol

import com.io.iot.robot.base.domain.patrol.HistoryApi
import com.io.iot.robot.base.domain.patrol.RunDetails
import com.io.iot.robot.base.domain.patrol.patrolBlock
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.ControlledRequestUseCase
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.PatrolProgress
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotEvent
import com.io.iot.robot.base.domain.robot.RobotGateway
import com.io.iot.robot.base.domain.robot.RobotStatus
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.domain.robot.robotError
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class PatrolOperation { START, STOP }

data class PatrolFailure(
    val operation: PatrolOperation,
    val error: RobotError,
)

/** 終わった巡回。details と error の両方が null なら、結果を読んでいる。 */
data class EndedPatrol(
    /** 巡回の id。分からなければ null で、最新の履歴を使う。 */
    val runId: String?,
    /** 地点の数。分からなければ null。 */
    val total: Int?,
    /** 終わったときに出ていた停止の理由。確認した後も、結果に並べて出す。 */
    val reasons: Set<StopReason>,
    val notified: Boolean = false,
    val details: RunDetails? = null,
    val error: RobotError? = null,
) {
    /** 保存できなかった地点がある。知らせが届かなくても、記録の数で気づく。 */
    val lacksVisits: Boolean get() = notified || details?.lacksVisits(total) == true
}

data class PatrolUiState(
    val connection: ConnectionState = ConnectionState.Disconnected,
    val status: RobotStatus? = null,
    val starting: Boolean = false,
    val stopping: Boolean = false,
    /** 保存していない変更があるまま始めようとした。 */
    val confirmingChanges: Boolean = false,
    /** 始めようとしたら、ほかの端末がルートを変えていた。 */
    val routeReplaced: Boolean = false,
    val failure: PatrolFailure? = null,
    val ended: EndedPatrol? = null,
) {
    /** false の間は、status が古い。 */
    val fresh: Boolean get() = connection is ConnectionState.Connected && status != null

    /** つなぎ直している間も、最後に届いた進み具合を残す。 */
    val patrolling: Boolean get() = status?.mode == Mode.PATROL
    val progress: PatrolProgress? get() = status?.patrol?.takeIf { patrolling }
    val otherControls: Boolean get() = fresh && status?.controller == Controller.OTHER
}

/** 巡回の開始、進み具合、中止、結果。始めた後は、この端末が離れても巡回は続く。 */
class PatrolViewModel(
    private val gateway: RobotGateway,
    private val requests: ControlledRequestUseCase,
    private val route: RouteViewModel,
    private val history: HistoryApi,
    private val scope: CoroutineScope,
    /** 結果を読んだ後に呼ぶ。 */
    private val onEnded: () -> Unit,
) {
    private val local = MutableStateFlow(PatrolUiState())
    val state: StateFlow<PatrolUiState> =
        combine(local, gateway.connection, gateway.status) { state, connection, status ->
            state.copy(connection = connection, status = status)
        }.stateIn(scope, SharingStarted.Eagerly, PatrolUiState())

    private var robot: PairedRobot? = null
    private var watching: Job? = null
    private var starting: Job? = null
    private var reading: Job? = null

    /** 今見ている巡回。切断しても残し、つなぎ直したときに終わっていれば、結果を読む。 */
    private var running: EndedPatrol? = null
    private val notSaved = mutableSetOf<String>()

    fun connect(robot: PairedRobot) {
        if (robot.robotId != this.robot?.robotId) {
            running = null
            notSaved.clear()
            reading?.cancel()
            local.value = PatrolUiState()
        }
        this.robot = robot
        watching?.cancel()
        watching =
            scope.launch {
                // 出来事は溜めておけないので、状態より先に受け取り始める
                launch(start = CoroutineStart.UNDISPATCHED) { gateway.events.collect(::receive) }
                combine(gateway.connection, gateway.status, ::Pair).collect { (connection, status) ->
                    if (connection is ConnectionState.Connected && status != null) follow(status)
                }
            }
    }

    /** 終わったかは mode で決める。 */
    private fun follow(status: RobotStatus) {
        val now = running
        when (status.mode) {
            Mode.PATROL -> {
                val progress = status.patrol
                val same = now != null && (progress == null || now.runId == null || now.runId == progress.runId)
                if (!same) {
                    // 前の結果を、今の巡回のものと取り違えさせない
                    reading?.cancel()
                    local.update { it.copy(ended = null) }
                }
                running =
                    EndedPatrol(
                        runId = progress?.runId ?: now?.runId,
                        total = progress?.total ?: now?.total,
                        reasons = status.reasons,
                    )
            }

            // behavior が応答しない。巡回が続いているかは分からない
            Mode.UNKNOWN -> {}

            else -> {
                if (now != null) {
                    running = null
                    finish(now.copy(reasons = now.reasons + status.reasons))
                }
            }
        }
    }

    private fun receive(event: RobotEvent) {
        val runId = event.detail ?: return
        when {
            event.kind == "patrol.visit" && event.code == "not_saved" -> {
                notSaved += runId
                local.update { state ->
                    state.copy(ended = state.ended?.let { if (it.runId == runId) it.copy(notified = true) else it })
                }
            }

            event.kind == "patrol.finished" -> {
                val now = running
                if (now != null) {
                    running = now.copy(runId = runId)
                } else if (local.value.ended?.runId != runId) {
                    // 短い巡回では、PATROL の status を一度も受け取らないことがある
                    val reasons =
                        gateway.status.value
                            ?.reasons
                            .orEmpty()
                    finish(EndedPatrol(runId, total = null, reasons = reasons))
                }
            }
        }
    }

    private fun finish(ended: EndedPatrol) {
        val robot = robot ?: return
        reading?.cancel()
        local.update { it.copy(ended = ended.copy(notified = ended.runId in notSaved, error = null)) }
        reading =
            scope.launch {
                val loaded = if (ended.runId != null) history.run(robot, ended.runId) else latest(robot)
                local.update { state ->
                    state.copy(ended = state.ended?.copy(details = loaded.getOrNull(), error = loaded.robotError))
                }
                onEnded()
            }
    }

    private suspend fun latest(robot: PairedRobot): Result<RunDetails> {
        val page = history.runs(robot, before = null).getOrElse { return Result.failure(it) }
        val newest = page.runs.firstOrNull() ?: return robotFailure(RobotError.NOT_FOUND)
        return history.run(robot, newest.id)
    }

    /** 結果を読めなかったときの「もう一度読む」。 */
    fun readAgain() {
        local.value.ended?.let(::finish)
    }

    // --- 開始と中止 ---

    fun start() {
        // 表示の更新を待たず、今の値で判断する
        val now = local.value
        val connected = gateway.connection.value is ConnectionState.Connected
        val status = gateway.status.value.takeIf { connected }
        if (now.starting) {
            return
        }
        if (route.state.value.changed) {
            local.update { it.copy(confirmingChanges = true) }
            return
        }
        if (patrolBlock(status, route.state.value.saved) != null) {
            return
        }
        local.update { it.copy(starting = true, failure = null, routeReplaced = false, ended = null) }
        starting =
            scope.launch {
                try {
                    startAfterCheck()
                } finally {
                    local.update { it.copy(starting = false) }
                }
            }
    }

    private suspend fun startAfterCheck() {
        when (val check = route.check()) {
            is RouteCheck.Same -> {
                val started = requests.startPatrol(check.revision)
                if (started.robotError == RobotError.REVISION_CONFLICT) {
                    // 確かめた後に変わった。新しいものを見せ、始め直すかは人に任せる
                    val again = route.check()
                    if (again is RouteCheck.Failed) fail(PatrolOperation.START, again.error) else showReplaced()
                } else if (started.isFailure) {
                    fail(PatrolOperation.START, started.robotError)
                } else {
                    // 応答より遅れて、PATROL の status が届く
                    withTimeoutOrNull(MODE_WAIT_MS) { gateway.status.first { it?.mode == Mode.PATROL } }
                }
            }

            RouteCheck.ChangedHere -> {
                local.update { it.copy(confirmingChanges = true) }
            }

            RouteCheck.ChangedOnRobot -> {
                showReplaced()
            }

            is RouteCheck.Failed -> {
                fail(PatrolOperation.START, check.error)
            }
        }
    }

    private fun showReplaced() = local.update { it.copy(routeReplaced = true) }

    /** 「中止」。応答があっても、mode が変わるまでは終わったとみなさない。 */
    fun stop() {
        if (local.value.stopping) {
            return
        }
        local.update { it.copy(stopping = true, failure = null) }
        scope.launch {
            try {
                val stopped = requests.stopPatrol()
                val ended =
                    withTimeoutOrNull(if (stopped.isSuccess) STOP_WAIT_MS else 0) {
                        gateway.status.first { it != null && it.mode != Mode.PATROL && it.mode != Mode.UNKNOWN }
                    }
                // 押した時に終わったところなら、断られていても、中止と同じ結果になる
                val mode = gateway.status.value?.mode
                if (ended == null && (mode == null || mode == Mode.PATROL || mode == Mode.UNKNOWN)) {
                    fail(PatrolOperation.STOP, stopped.robotError ?: RobotError.NO_RESPONSE)
                }
            } finally {
                local.update { it.copy(stopping = false) }
            }
        }
    }

    /** 画面を離れた。まだ始めていなければ、始めない。始めた巡回は止めない（OQ-31）。 */
    suspend fun interrupt() {
        starting?.cancelAndJoin()
        starting = null
    }

    fun answerChanges() = local.update { it.copy(confirmingChanges = false) }

    fun dismiss() = local.update { it.copy(failure = null, routeReplaced = false) }

    fun dismissEnded() = local.update { it.copy(ended = null) }

    private fun fail(
        operation: PatrolOperation,
        error: RobotError?,
    ) = local.update { it.copy(failure = PatrolFailure(operation, error ?: RobotError.UNKNOWN)) }

    private companion object {
        const val MODE_WAIT_MS = 1000L
        const val STOP_WAIT_MS = 3000L
    }
}

package com.io.iot.robot.base.presentation.patrol

import com.io.iot.robot.base.domain.action.ActionApi
import com.io.iot.robot.base.domain.action.SavedAction
import com.io.iot.robot.base.domain.patrol.Route
import com.io.iot.robot.base.domain.patrol.RouteApi
import com.io.iot.robot.base.domain.patrol.RouteHome
import com.io.iot.robot.base.domain.patrol.RoutePlace
import com.io.iot.robot.base.domain.patrol.RouteProblem
import com.io.iot.robot.base.domain.patrol.Waypoint
import com.io.iot.robot.base.domain.patrol.forWarning
import com.io.iot.robot.base.domain.patrol.problems
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RequestIds
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 出発点の行の名前。地点の id は空にできないので、重ならない。 */
internal const val HOME_ROW = ""

/** 警告に最初に選んでおく、標準のアクション。 */
private const val DEFAULT_WARNING = "warn"

enum class RouteOperation { LOAD, SAVE }

data class RouteFailure(
    val operation: RouteOperation,
    val error: RobotError,
)

data class RouteUiState(
    /** 本体にある設定。まだ読めていなければ null。 */
    val saved: Route? = null,
    /** 画面で編集しているもの。 */
    val editing: Route = Route.EMPTY,
    /** 本体のアクション。まだ読めていなければ null。 */
    val actions: List<SavedAction>? = null,
    /** 欄を開いている行。 */
    val opened: String? = null,
    /** 変わったら、打ちかけの文字を捨てる。 */
    val inputRevision: Int = 0,
    val loading: Boolean = false,
    val saving: Boolean = false,
    val failure: RouteFailure? = null,
    /** ほかの端末が先に変えていて、保存を断られた。 */
    val conflict: Boolean = false,
) {
    val problems: List<RouteProblem> = editing.problems(actions)
    val changed: Boolean get() = saved != null && !editing.sameAs(saved)
    val canEdit: Boolean get() = saved != null && !saving
    val canSave: Boolean get() = changed && problems.isEmpty() && !saving && !conflict
    val warnings: List<SavedAction> get() = actions.orEmpty().forWarning()

    fun problemsOf(row: String): List<RouteProblem> {
        val place =
            if (row == HOME_ROW) {
                RoutePlace.Home
            } else {
                RoutePlace.Point(editing.waypoints.indexOfFirst { it.id == row })
            }
        return problems.filter { it.place == place }
    }
}

/** 本体と、画面に出ているものの比べ方。 */
internal sealed interface RouteCheck {
    /** 同じ。revision は、今読んだ本体の版。 */
    data class Same(
        val revision: Int,
    ) : RouteCheck

    data object ChangedHere : RouteCheck

    data object ChangedOnRobot : RouteCheck

    data class Failed(
        val error: RobotError?,
    ) : RouteCheck
}

/** 巡回の設定の編集。ロボットは動かさない。タブを移っても、編集は残す。 */
class RouteViewModel(
    private val api: RouteApi,
    private val actions: ActionApi,
    private val ids: RequestIds,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(RouteUiState())
    val state: StateFlow<RouteUiState> = _state.asStateFlow()

    private var robot: PairedRobot? = null
    private var loading: Job? = null

    /** 機体をつなぎ替えるたびに増やす。前の機体への要求の応答を、今の機体の画面に書かないため。 */
    private var generation = 0

    /** つなぐ機体が変わった。前の機体の設定を見せない。 */
    fun connect(robot: PairedRobot) {
        if (robot.robotId == this.robot?.robotId) {
            // 切断してつなぎ直しただけなら、保存していない編集を残す
            this.robot = robot
            return
        }
        loading?.cancel()
        generation++
        this.robot = robot
        _state.value = RouteUiState()
    }

    /** 本体から読む。保存していない変更があれば、それを残す。 */
    fun refresh() {
        val robot = robot ?: return
        loading?.cancel()
        _state.update { it.copy(loading = true) }
        loading =
            scope.launch {
                actions.list(robot).onSuccess { list -> _state.update { it.copy(actions = list.actions) } }
                val loaded = api.load(robot)
                _state.update { now ->
                    val route = loaded.getOrNull()
                    val others = now.failure?.takeIf { it.operation != RouteOperation.LOAD }
                    val failure = loaded.robotError?.let { RouteFailure(RouteOperation.LOAD, it) }
                    // 保存している間に届いた古い値で、保存した後の版を戻さない
                    val shown = if (route == null || now.changed || now.saving) now else now.showing(route)
                    shown.copy(loading = false, failure = failure ?: others)
                }
            }
    }

    // --- 編集 ---

    fun open(row: String?) = _state.update { it.copy(opened = row, inputRevision = it.inputRevision + 1) }

    fun addHome(name: String) {
        edit { it.withHome(name) }
        open(HOME_ROW)
    }

    fun changeHome(change: (RouteHome) -> RouteHome) = edit { it.copy(home = it.home?.let(change)) }

    fun add(name: String) {
        val now = _state.value
        if (!now.canEdit || !now.editing.canAdd) {
            return
        }
        val id = ids.next()
        edit { it.add(id, name, DEFAULT_WARNING) }
        open(id)
    }

    fun change(
        id: String,
        change: (Waypoint) -> Waypoint,
    ) = edit { it.change(id, change) }

    fun move(
        id: String,
        steps: Int,
    ) = edit { it.move(id, steps) }

    fun remove(id: String) = edit { it.remove(id) }

    /** 本体にあるものへ戻す。 */
    fun discard() =
        _state.update { now ->
            if (now.saved == null || now.saving) now else now.showing(now.saved).copy(failure = null)
        }

    private fun edit(change: (Route) -> Route) =
        _state.update { if (it.canEdit) it.copy(editing = change(it.editing)) else it }

    private fun RouteUiState.showing(route: Route) =
        copy(saved = route, editing = route, conflict = false, inputRevision = inputRevision + 1)

    // --- 保存 ---

    fun save() {
        val now = _state.value
        val robot = robot ?: return
        if (!now.canSave) {
            return
        }
        _state.value = now.copy(saving = true, failure = null)
        val asked = generation
        scope.launch {
            val sent = now.editing
            val saved = api.save(robot, sent)
            if (asked != generation) return@launch
            _state.update {
                val revision = saved.getOrNull()
                val error = saved.robotError
                when {
                    revision != null -> {
                        it.showing(sent.copy(revision = revision)).copy(saving = false)
                    }

                    error == RobotError.REVISION_CONFLICT -> {
                        it.copy(saving = false, conflict = true)
                    }

                    else -> {
                        it.copy(saving = false, failure = RouteFailure(RouteOperation.SAVE, error!!))
                    }
                }
            }
        }
    }

    /** 版の食い違いで、「読み直す」。この端末の変更は捨てる。 */
    fun takeTheirs() = resolve { it.showing(checkNotNull(it.saved)) }

    /**
     * 版の食い違いで、「編集を続ける」。
     *
     * 今の版を元にし直す。次に保存すると、ほかの端末の変更を置き換えることを、案内の文で伝えてある。
     */
    fun keepMine() = resolve { it.copy(editing = it.editing.copy(revision = checkNotNull(it.saved).revision)) }

    private fun resolve(choose: (RouteUiState) -> RouteUiState) {
        val now = _state.value
        val robot = robot ?: return
        if (!now.conflict || now.saving) {
            return
        }
        _state.value = now.copy(saving = true, failure = null)
        val asked = generation
        scope.launch {
            val loaded = api.load(robot)
            if (asked != generation) return@launch
            _state.update {
                val route = loaded.getOrNull()
                if (route == null) {
                    it.copy(saving = false, failure = RouteFailure(RouteOperation.LOAD, loaded.robotError!!))
                } else {
                    choose(it.copy(saved = route, conflict = false)).copy(saving = false)
                }
            }
        }
    }

    fun dismiss() = _state.update { it.copy(failure = null) }

    /**
     * 始める直前に、本体のルートが画面と同じかを確かめる。
     *
     * ほかの端末が変えていたら、画面を新しいものに替える。見ていないルートで走らせないため。
     */
    internal suspend fun check(): RouteCheck {
        val robot = robot ?: return RouteCheck.Failed(RobotError.NOT_CONNECTED)
        val asked = generation
        val loaded = api.load(robot)
        if (asked != generation) return RouteCheck.Failed(RobotError.NOT_CONNECTED)
        val route = loaded.getOrElse { return RouteCheck.Failed(loaded.robotError) }
        val now = _state.value
        return when {
            now.changed || now.saving -> {
                RouteCheck.ChangedHere
            }

            now.saved != null && route.sameAs(now.editing) -> {
                RouteCheck.Same(route.revision)
            }

            else -> {
                _state.update { it.showing(route) }
                RouteCheck.ChangedOnRobot
            }
        }
    }
}

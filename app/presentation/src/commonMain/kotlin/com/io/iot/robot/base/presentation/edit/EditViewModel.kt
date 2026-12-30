package com.io.iot.robot.base.presentation.edit

import com.io.iot.robot.base.domain.action.ActionApi
import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionDraft
import com.io.iot.robot.base.domain.action.ActionDraftStore
import com.io.iot.robot.base.domain.action.ActionHistory
import com.io.iot.robot.base.domain.action.ActionPoint
import com.io.iot.robot.base.domain.action.ActionProblem
import com.io.iot.robot.base.domain.action.ActionTrack
import com.io.iot.robot.base.domain.action.PointEdit
import com.io.iot.robot.base.domain.action.PointRef
import com.io.iot.robot.base.domain.action.addPoint
import com.io.iot.robot.base.domain.action.addPointAfter
import com.io.iot.robot.base.domain.action.changeDuration
import com.io.iot.robot.base.domain.action.changePoint
import com.io.iot.robot.base.domain.action.duplicate
import com.io.iot.robot.base.domain.action.movePoint
import com.io.iot.robot.base.domain.action.problems
import com.io.iot.robot.base.domain.action.removePoint
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RequestIds
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotError
import com.io.iot.robot.base.presentation.actions.ActionFailure
import com.io.iot.robot.base.presentation.actions.ActionOperation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class EditUiState(
    val history: ActionHistory,
    /** 本体にある定義。まだ保存していないものでは null。 */
    val base: ActionDefinition?,
    /** base の版。本体が、ほかの端末の変更に気づくために使う。 */
    val baseRevision: Int?,
    val selected: PointRef? = null,
    /** 数字の欄に打ちかけの文字を、捨てる時に変える番号。 */
    val revision: Int = 0,
    val saving: Boolean = false,
    val failure: ActionFailure? = null,
    val confirmingClose: Boolean = false,
    val previewing: Boolean = false,
    /** ほかの端末が先に変えていて、断られた。 */
    val conflict: Boolean = false,
) {
    val definition: ActionDefinition get() = history.current
    val problems: List<ActionProblem> = history.current.problems()
    val changed: Boolean get() = definition != base
    val canSave: Boolean get() = problems.isEmpty() && changed && !saving && !conflict
}

/** アクションの編集。ロボットは動かさない。 */
class EditViewModel(
    private val api: ActionApi,
    private val drafts: ActionDraftStore,
    private val ids: RequestIds,
    private val scope: CoroutineScope,
    private val onClosed: () -> Unit,
) {
    private val _state = MutableStateFlow<EditUiState?>(null)
    val state: StateFlow<EditUiState?> = _state.asStateFlow()

    private var robot: PairedRobot? = null
    private var writer: Job? = null
    private var pending = MutableStateFlow<ActionDraft?>(null)

    /** 動かし始めたときの定義と点。動かす間は、いつもここから計算する。途中で追い越した点の順番が戻るように。 */
    private class Move(
        val key: Any,
        val from: ActionDefinition,
        val point: PointRef,
    )

    private var move: Move? = null
    private var drags = 0

    /** 応答が届かずに送り直しても、複製が2つにならないように、同じ id を使う。 */
    private var copyId: String? = null

    fun open(
        robot: PairedRobot,
        definition: ActionDefinition,
        base: ActionDefinition?,
        baseRevision: Int?,
    ) {
        this.robot = robot
        copyId = null
        move = null
        pending = MutableStateFlow(null)
        _state.value = EditUiState(ActionHistory(definition), base, baseRevision)
        startWriter()
        // 複製しただけの新しいものも、残しておく
        if (definition != base) {
            pending.value = ActionDraft(definition, base, baseRevision)
        }
    }

    fun setName(name: String) = edit(gesture = "name") { it.copy(name = name) }

    fun setDuration(
        durationMs: Double,
        typed: Boolean,
    ) = edit(gesture = "duration".takeIf { typed }) { it.changeDuration(durationMs) }

    fun select(point: PointRef?) {
        move = null
        update { it.copy(selected = point, revision = it.revision + 1) }
    }

    fun add(
        track: ActionTrack,
        timeMs: Double,
    ) = place { it.addPoint(track, timeMs) }

    /** ドラッグや長押しができなくても足せるように、空いている時刻を選んで足す。 */
    fun addAfterSelected(track: ActionTrack) {
        val now = _state.value ?: return
        val selected = now.selected?.takeIf { it.track == track }
        val points = now.definition.points(track)
        val after = selected?.let { points[it.index] } ?: points.lastOrNull()
        place { it.addPointAfter(track, after?.timeMs ?: -1) }
    }

    fun startDrag(point: PointRef) {
        val definition = _state.value?.definition ?: return
        select(point)
        move = Move("drag:${++drags}", definition, point)
    }

    /** 動かし始めからの、時間の差。 */
    fun drag(deltaMs: Double) {
        val move = move ?: return
        moveTo(move, move.from.points(move.point.track)[move.point.index].timeMs + deltaMs)
    }

    /** 選んだ点の時刻を、数字で変える。typed は、打っている途中。1文字ずつを別の変更にしない。 */
    fun setTime(
        timeMs: Double,
        typed: Boolean,
    ) {
        val now = _state.value ?: return
        val point = now.selected ?: return
        if (!typed) {
            move = null
        }
        val key = "time:${now.revision}"
        val current = move?.takeIf { typed && it.key == key } ?: Move(key, now.definition, point)
        move = current.takeIf { typed }
        moveTo(current, timeMs, gesture = key.takeIf { typed })
    }

    fun setValue(
        value: ActionPoint,
        typed: Boolean,
    ) {
        move = null
        val now = _state.value ?: return
        val point = now.selected ?: return
        edit(gesture = "value:${now.revision}".takeIf { typed }) { it.changePoint(point, value) }
    }

    fun removeSelected() {
        val point = _state.value?.selected ?: return
        move = null
        edit { it.removePoint(point) }
        select(null)
    }

    fun undo() {
        val now = _state.value ?: return
        if (now.saving || !now.history.canUndo) {
            return
        }
        move = null
        change(now.copy(history = now.history.undo(), selected = null, revision = now.revision + 1))
    }

    /** 不合格の間は、図でも動きを計算できない。 */
    fun setPreviewing(previewing: Boolean) =
        update { it.copy(previewing = previewing && it.problems.isEmpty(), confirmingClose = false) }

    fun save() {
        val now = _state.value ?: return
        val robot = robot ?: return
        if (!now.canSave) {
            return
        }
        _state.value = now.copy(saving = true, failure = null, confirmingClose = false)
        scope.launch {
            val saved = api.save(robot, now.definition, now.baseRevision)
            when {
                saved.isSuccess -> {
                    // 下書きが消えなくても、本体と同じ内容なら一覧には出ない
                    discardDraft(robot, now.definition.id)
                    close()
                }

                // 保存を断る理由のうち、INVALID_STATE は、版が古いときだけに使われる
                saved.robotError == RobotError.INVALID_STATE -> {
                    update { it.copy(saving = false, conflict = true) }
                }

                else -> {
                    update { it.copy(saving = false, failure = failureOf(ActionOperation.SAVE, saved)) }
                }
            }
        }
    }

    /** 本体の今の定義に置き換える。この端末の変更は、元に戻せる。 */
    fun reload() {
        val robot = robot ?: return
        val now = startResolving() ?: return
        scope.launch {
            val loaded = api.list(robot)
            val list = loaded.getOrNull()
            val found = list?.actions?.firstOrNull { it.definition.id == now.definition.id }
            when {
                list == null -> {
                    update { it.copy(saving = false, failure = failureOf(ActionOperation.LIST, loaded)) }
                }

                found == null -> {
                    // 消されていた。編集は捨てず、新しいものとして保存できるようにする
                    val failure = ActionFailure(ActionOperation.SAVE, RobotError.NOT_FOUND)
                    change(now.resolved(base = null, baseRevision = null).copy(failure = failure))
                }

                else -> {
                    val history = now.history.edit(found.definition)
                    change(now.resolved(found.definition, found.revision).copy(history = history))
                }
            }
        }
    }

    /** この端末の変更を、別のアクションとして保存する。 */
    fun saveCopy(suffix: String) {
        val robot = robot ?: return
        val now = startResolving() ?: return
        scope.launch {
            val id = copyId ?: ids.next().also { copyId = it }
            val saved = api.save(robot, now.definition.duplicate(id, suffix), revision = null)
            if (saved.isSuccess) {
                discardDraft(robot, now.definition.id)
                close()
            } else {
                if (saved.robotError == RobotError.INVALID_STATE) {
                    // 前の複製は届いていて、その後に編集していた。次は別の id にする
                    copyId = null
                }
                update { it.copy(saving = false, failure = failureOf(ActionOperation.SAVE, saved)) }
            }
        }
    }

    private fun startResolving(): EditUiState? {
        val now = _state.value?.takeIf { it.conflict && !it.saving } ?: return null
        _state.value = now.copy(saving = true, failure = null, confirmingClose = false)
        return now
    }

    private fun EditUiState.resolved(
        base: ActionDefinition?,
        baseRevision: Int?,
    ) = copy(
        base = base,
        baseRevision = baseRevision,
        conflict = false,
        failure = null,
        selected = null,
        revision = revision + 1,
    )

    /** 閉じる。保存していない変更があれば、先に確かめる。 */
    fun requestClose() {
        val now = _state.value ?: return
        when {
            now.saving -> {}

            now.previewing -> {
                setPreviewing(false)
            }

            now.changed -> {
                _state.value = now.copy(confirmingClose = true)
            }

            else -> {
                discard()
            }
        }
    }

    fun continueEditing() = update { it.copy(confirmingClose = false) }

    /** 下書きに残して閉じる。書けていなければ閉じない。 */
    fun keepAndClose() {
        val now = _state.value ?: return
        val robot = robot ?: return
        scope.launch {
            val saved = drafts.save(robot.robotId, ActionDraft(now.definition, now.base, now.baseRevision))
            if (saved.isSuccess) {
                stopWriter()
                close()
            } else {
                update { it.copy(failure = failureOf(ActionOperation.DRAFT, saved)) }
            }
        }
    }

    fun discard() {
        val now = _state.value ?: return
        val robot = robot ?: return
        scope.launch {
            val removed = discardDraft(robot, now.definition.id)
            if (removed.isSuccess) {
                close()
            } else {
                startWriter()
                update { it.copy(failure = failureOf(ActionOperation.DRAFT, removed)) }
            }
        }
    }

    private fun failureOf(
        operation: ActionOperation,
        result: Result<*>,
    ) = ActionFailure(operation, result.robotError ?: RobotError.UNKNOWN)

    private fun update(change: (EditUiState) -> EditUiState) = _state.update { it?.let(change) }

    private fun moveTo(
        move: Move,
        timeMs: Double,
        gesture: Any? = move.key,
    ) {
        val moved = move.from.movePoint(move.point, timeMs)
        edit(gesture) { moved.definition }
        update { it.copy(selected = moved.point) }
    }

    private fun place(edit: (ActionDefinition) -> PointEdit?) {
        val now = _state.value ?: return
        val placed = edit(now.definition) ?: return
        edit { placed.definition }
        select(placed.point)
    }

    private fun edit(
        gesture: Any? = null,
        change: (ActionDefinition) -> ActionDefinition,
    ) {
        val now = _state.value ?: return
        // 保存している間の変更は、保存した後に失われる
        if (!now.saving) {
            change(now.copy(history = now.history.edit(change(now.definition), gesture)))
        }
    }

    /** 変更のたびに下書きへ残す。途中でアプリが終わっても、続きから編集できる。 */
    private fun change(next: EditUiState) {
        _state.value = next.copy(confirmingClose = false)
        pending.value = ActionDraft(next.definition, next.base, next.baseRevision)
    }

    private fun startWriter() {
        val robot = robot ?: return
        val pending = pending
        writer?.cancel()
        writer =
            scope.launch {
                // 書く間に次の変更が来たら、最後のものだけを書く
                pending.filterNotNull().collect { draft ->
                    val saved = drafts.save(robot.robotId, draft)
                    update {
                        val others = it.failure?.takeIf { failure -> failure.operation != ActionOperation.DRAFT }
                        it.copy(failure = if (saved.isFailure) failureOf(ActionOperation.DRAFT, saved) else others)
                    }
                }
            }
    }

    private suspend fun stopWriter() {
        writer?.cancelAndJoin()
        writer = null
    }

    /** 書きかけの下書きが後から戻らないように、書く側を先に止める。 */
    private suspend fun discardDraft(
        robot: PairedRobot,
        actionId: String,
    ): Result<Unit> {
        stopWriter()
        return drafts.remove(robot.robotId, actionId)
    }

    private fun close() {
        _state.value = null
        onClosed()
    }
}

package com.io.iot.robot.base.presentation.history

import com.io.iot.robot.base.domain.patrol.CachedHistory
import com.io.iot.robot.base.domain.patrol.CachedRun
import com.io.iot.robot.base.domain.patrol.HistoryStore
import com.io.iot.robot.base.domain.patrol.HistoryUseCase
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HistoryUiState(
    val robot: PairedRobot? = null,
    val history: CachedHistory = CachedHistory(),
    val syncing: Boolean = false,
    /** これから取り込む写真の数。一覧を読んでいる間は null。 */
    val photosLeft: Int? = null,
    val failure: RobotError? = null,
    val openedId: String? = null,
    /** 開いている巡回の写真。 */
    val photos: Map<String, ByteArray> = emptyMap(),
    /** すべての機体の写真の合計。 */
    val photoBytes: Long = 0,
    val confirmingDelete: Boolean = false,
    val deleting: Boolean = false,
    val deleted: Boolean = false,
    val deleteFailure: RobotError? = null,
) {
    /** 本体で消えて、一覧からなくなったら null。 */
    val opened: CachedRun? get() = history.runs.firstOrNull { it.details.run.id == openedId }
}

/** 端末に取り込んだ履歴と写真。つながっていなくても見られる。 */
class HistoryViewModel(
    private val useCase: HistoryUseCase,
    private val store: HistoryStore,
    private val scope: CoroutineScope,
) {
    private val local = MutableStateFlow(HistoryUiState())
    val state: StateFlow<HistoryUiState> =
        combine(local, store.photoBytes) { state, bytes -> state.copy(photoBytes = bytes) }
            .stateIn(scope, SharingStarted.Eagerly, HistoryUiState())

    private var watching: Job? = null
    private var syncing: Job? = null
    private var again = false

    fun show(robot: PairedRobot) {
        if (robot.robotId == local.value.robot?.robotId) {
            local.update { it.copy(robot = robot) }
            return
        }
        closeRun()
        local.update { HistoryUiState(robot) }
        watching?.cancel()
        watching =
            scope.launch {
                store.history(robot.robotId).collect { history ->
                    local.update { it.copy(history = history) }
                    // 開いている間に取り込めた写真も出す
                    loadPhotos()
                }
            }
    }

    /** 本体から取り込む。取り込んでいる途中なら、終わった後にもう一度行う。 */
    fun sync(robot: PairedRobot) {
        if (syncing?.isActive == true) {
            again = true
            return
        }
        local.update { it.copy(syncing = true, failure = null) }
        // すぐに終わっても syncing と比べられるように、入れてから始める
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    do {
                        again = false
                        val synced = useCase.sync(robot) { left -> local.update { it.copy(photosLeft = left) } }
                        local.update { it.copy(failure = synced.robotError, photosLeft = null) }
                    } while (again && synced.isSuccess)
                } finally {
                    // 取り消した後に始めた、次の取り込みの表示を消さない
                    if (syncing === coroutineContext[Job]) {
                        local.update { it.copy(syncing = false, photosLeft = null) }
                    }
                }
            }
        syncing = job
        job.start()
    }

    /** 途中でやめる。続きは、次に取り込むときに読む。 */
    suspend fun cancelSync() {
        again = false
        syncing?.cancelAndJoin()
    }

    fun openRun(runId: String) {
        local.update { it.copy(openedId = runId, photos = emptyMap()) }
        val visits =
            local.value.opened
                ?.details
                ?.visits
                .orEmpty()
        store.protect(visits.mapNotNullTo(mutableSetOf()) { it.photoId })
        scope.launch { loadPhotos() }
    }

    fun closeRun() {
        store.protect(emptySet())
        local.update { it.copy(openedId = null, photos = emptyMap()) }
    }

    private suspend fun loadPhotos() {
        val now = local.value
        val robot = now.robot ?: return
        val opened = now.opened ?: return
        for (photoId in opened.photoIds - now.photos.keys) {
            val jpeg = store.photo(robot.robotId, photoId).getOrNull() ?: continue
            local.update { if (it.openedId == now.openedId) it.copy(photos = it.photos + (photoId to jpeg)) else it }
        }
        // 本体で消された写真は、画面にも残さない
        local.update { it.copy(photos = it.photos.filterKeys(it.opened?.photoIds.orEmpty()::contains)) }
    }

    fun dismiss() = local.update { it.copy(failure = null) }

    // --- 一括削除 ---

    fun askDelete(asking: Boolean) =
        local.update { it.copy(confirmingDelete = asking, deleted = false, deleteFailure = null) }

    fun deleteAll(robot: PairedRobot) {
        if (local.value.deleting) {
            return
        }
        local.update { it.copy(deleting = true) }
        scope.launch {
            try {
                // 取り込みを待つと、写真の数だけ長くかかる
                cancelSync()
                val deleted = useCase.deleteAll(robot)
                local.update { it.copy(deleted = deleted.isSuccess, deleteFailure = deleted.robotError) }
            } finally {
                local.update { it.copy(deleting = false, confirmingDelete = false) }
            }
        }
    }
}

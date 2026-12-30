package com.io.iot.robot.base.data.local

import com.io.iot.robot.base.data.remote.decodeAction
import com.io.iot.robot.base.data.remote.encodeAction
import com.io.iot.robot.base.domain.action.ActionDraft
import com.io.iot.robot.base.domain.action.ActionDraftStore
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerializationException

class RoomActionDraftStore(
    private val database: AppDatabase,
    private val nowMs: () -> Long,
) : ActionDraftStore {
    override fun drafts(robotId: String): Flow<List<ActionDraft>> =
        flow { emitAll(database.actionDrafts().drafts(robotId)) }
            .map { rows -> rows.mapNotNull { it.toDraft() } }
            // 下書きが読めなくても、一覧と再生は使えるようにする
            .catch { emit(emptyList()) }

    override suspend fun save(
        robotId: String,
        draft: ActionDraft,
    ): Result<Unit> =
        guarded {
            database.actionDrafts().save(
                ActionDraftRow(
                    robotId = robotId,
                    actionId = draft.definition.id,
                    definition = encodeAction(draft.definition),
                    base = draft.base?.let(::encodeAction),
                    baseRevision = draft.baseRevision,
                    updatedAtMs = nowMs(),
                ),
            )
        }

    override suspend fun remove(
        robotId: String,
        actionId: String,
    ): Result<Unit> = guarded { database.actionDrafts().remove(robotId, actionId) }

    override suspend fun removeAll(robotId: String): Result<Unit> =
        guarded { database.actionDrafts().removeAll(robotId) }

    private fun ActionDraftRow.toDraft(): ActionDraft? =
        try {
            ActionDraft(decodeAction(definition), base?.let(::decodeAction), baseRevision)
        } catch (_: SerializationException) {
            null
        }

    private suspend fun guarded(block: suspend () -> Unit): Result<Unit> =
        try {
            block()
            Result.success(Unit)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            robotFailure(RobotError.STORAGE_FAILED)
        }
}

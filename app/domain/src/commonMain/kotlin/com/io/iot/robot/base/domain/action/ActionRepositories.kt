package com.io.iot.robot.base.domain.action

import com.io.iot.robot.base.domain.robot.PairedRobot
import kotlinx.coroutines.flow.Flow

/** 本体のアクションの一覧。unreadable は、このアプリが知らない書き方のため読めなかった件数。 */
data class ActionList(
    val actions: List<SavedAction>,
    val unreadable: Int = 0,
)

/** 本体のアクションの読み書き（HTTP）。操縦権は要らない。 */
interface ActionApi {
    suspend fun list(robot: PairedRobot): Result<ActionList>

    /** 同じ id があれば置き換える。 */
    suspend fun save(
        robot: PairedRobot,
        definition: ActionDefinition,
    ): Result<Unit>

    suspend fun delete(
        robot: PairedRobot,
        actionId: String,
    ): Result<Unit>
}

/** 本体へ保存していない編集。base は、編集を始めたときに本体にあった定義。新しいものでは null。 */
data class ActionDraft(
    val definition: ActionDefinition,
    val base: ActionDefinition?,
)

/** 編集中の定義を、アプリが終わっても残す。 */
interface ActionDraftStore {
    fun drafts(robotId: String): Flow<List<ActionDraft>>

    suspend fun save(
        robotId: String,
        draft: ActionDraft,
    ): Result<Unit>

    suspend fun remove(
        robotId: String,
        actionId: String,
    ): Result<Unit>

    /** 機体の登録を解除したとき。 */
    suspend fun removeAll(robotId: String): Result<Unit>
}

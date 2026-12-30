package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.action.ActionApi
import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionList
import com.io.iot.robot.base.domain.action.BUILTIN_ACTION_IDS
import com.io.iot.robot.base.domain.action.SavedAction
import com.io.iot.robot.base.domain.action.isActionId
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.decodeFromJsonElement

class ActionHttpApi(
    http: RobotHttp,
    tokens: TokenStore,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ActionApi {
    private val api = RobotApi(http, tokens, dispatcher)

    override suspend fun list(robot: PairedRobot): Result<ActionList> =
        api.call(robot, HttpMethod.Get, "/v1/actions") { text ->
            val elements = protocolJson.decodeFromString<ActionsResponseDto>(text).actions
            val actions =
                elements.mapNotNull {
                    try {
                        val saved = protocolJson.decodeFromJsonElement<SavedActionDto>(it)
                        val definition = saved.definition.toDomain()
                        SavedAction(definition, saved.revision, builtin = definition.id in BUILTIN_ACTION_IDS)
                    } catch (_: SerializationException) {
                        null
                    }
                }
            ActionList(actions, unreadable = elements.size - actions.size)
        }

    override suspend fun save(
        robot: PairedRobot,
        definition: ActionDefinition,
        revision: Int?,
    ): Result<Unit> = callFor(robot, HttpMethod.Put, definition.id, encodeSave(definition, revision))

    override suspend fun delete(
        robot: PairedRobot,
        actionId: String,
    ): Result<Unit> = callFor(robot, HttpMethod.Delete, actionId, body = null)

    private suspend fun callFor(
        robot: PairedRobot,
        method: HttpMethod,
        actionId: String,
        body: String?,
    ): Result<Unit> =
        // 斜線や点を含む id は、別のパスを指しうる
        if (isActionId(actionId)) {
            api.call(robot, method, "/v1/actions/$actionId", body) { }
        } else {
            robotFailure(RobotError.INVALID_REQUEST)
        }
}

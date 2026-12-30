package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionPoint
import com.io.iot.robot.base.domain.action.SavedAction
import com.io.iot.robot.base.domain.patrol.MissReason
import com.io.iot.robot.base.domain.patrol.RouteRule
import com.io.iot.robot.base.domain.patrol.RunResult
import com.io.iot.robot.base.domain.patrol.problems
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 本体と同じ例で、ルートの検証の合否と、履歴の読み方がそろうことを確かめる。 */
class PatrolContractTest {
    private fun vector(name: String) = Json.parseToJsonElement(ProtocolVectors.all.getValue("http/$name")).jsonObject

    private fun cases(
        name: String,
        kind: String,
    ) = vector(name).getValue(kind).jsonArray.map { it.jsonObject }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private fun JsonObject.message() = getValue("message").toString()

    private val actions =
        vector("route").getValue("actions").jsonArray.map { it.jsonObject }.map {
            val drive =
                if (it
                        .getValue(
                            "drives",
                        ).jsonPrimitive.boolean
                ) {
                    listOf(ActionPoint.Drive(0, 0.0, 0.0))
                } else {
                    null
                }
            SavedAction(ActionDefinition(it.text("id"), "名前", 1000, drive = drive), revision = 1, builtin = true)
        }

    @Test
    fun acceptsTheRoutesThatTheRobotAccepts() {
        for (case in cases("route", "valid")) {
            val route = decodeRoute(case.message())
            assertEquals(emptyList(), route.problems(actions), case.text("name"))
            assertEquals(route, decodeRoute(encodeRoute(route)), case.text("name"))
        }
    }

    /** P4b-04。 */
    @Test
    fun rejectsTheRoutesThatTheRobotRejectsAtTheSamePlace() {
        val unreadable = mutableSetOf<String>()
        val rules = mutableSetOf<RouteRule>()
        for (case in cases("route", "invalid")) {
            val name = case.text("name")
            val route =
                try {
                    decodeRoute(case.message())
                } catch (_: SerializationException) {
                    unreadable += name
                    continue
                }
            val problems = route.problems(actions)
            assertEquals(case.text("path"), problems.firstOrNull()?.path, name)
            problems.mapTo(rules) { it.rule }
        }
        // 型の違いは、編集画面では作れない。読む段階で断る
        assertEquals(setOf("revisionがない", "温度が文字列"), unreadable)
        // 例が1つもない決まりは、そろっているか分からない
        assertEquals(RouteRule.entries.toSet(), rules)
    }

    @Test
    fun writesMissingLimitsAsNull() {
        val route = decodeRoute(cases("route", "valid").first { it.text("name") == "しきい値がない" }.message())
        val sent = Json.parseToJsonElement(encodeRoute(route)).jsonObject
        val waypoint =
            sent
                .getValue("waypoints")
                .jsonArray
                .single()
                .jsonObject
        for (key in listOf("temp_min", "temp_max", "humid_min", "humid_max")) {
            assertEquals(JsonNull, waypoint.getValue(key), key)
        }
        // 未登録の出発点も、省かずに送る
        val empty = decodeRoute(cases("route", "valid").first { it.text("name") == "未登録" }.message())
        assertEquals(JsonNull, Json.parseToJsonElement(encodeRoute(empty)).jsonObject.getValue("home"))
    }

    @Test
    fun readsTheHistory() {
        for (case in cases("runs.response", "valid")) {
            val page = protocolJson.decodeFromString<RunsDto>(case.message()).toDomain()
            assertEquals(RunResult.COMPLETED, page.runs.single().result, case.text("name"))
        }
        val runs = cases("run.response", "valid").map { protocolJson.decodeFromString<RunDto>(it.message()) }
        for (details in runs.map { it.toDetails() }) {
            val visit = details.visits.single()
            assertEquals(visit.reached, visit.reason == null)
            assertTrue(details.run.isFinished)
        }
        assertTrue(
            runs.any {
                it
                    .toDetails()
                    .visits
                    .single()
                    .reason == MissReason.NOT_FOUND
            },
        )
        // 知らない結果でも、一覧は読める
        val unknown = runs.first().copy(result = "abducted", visits = null).toDetails()
        assertEquals(RunResult.UNKNOWN, unknown.run.result)
        assertEquals(emptyList(), unknown.visits)
    }
}

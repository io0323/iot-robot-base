package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionPoint
import com.io.iot.robot.base.domain.action.ActionRule
import com.io.iot.robot.base.domain.action.angleAt
import com.io.iot.robot.base.domain.action.problems
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 本体と同じ例で、検証の合否と補間の値がそろうことを確かめる。 */
class ActionContractTest {
    private fun vector(name: String) = Json.parseToJsonElement(ProtocolVectors.all.getValue(name)).jsonObject

    private fun cases(kind: String) = vector("action/definition").getValue(kind).jsonArray.map { it.jsonObject }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private fun read(case: JsonObject): ActionDefinition? =
        try {
            decodeAction(case.getValue("message").toString())
        } catch (_: SerializationException) {
            null
        }

    @Test
    fun acceptsWhatTheRobotAccepts() {
        for (case in cases("valid")) {
            val definition = checkNotNull(read(case)) { case.text("name") }
            assertEquals(emptyList(), definition.problems(), case.text("name"))
            // 送った形を読み直しても、同じ定義になる
            assertEquals(definition, decodeAction(encodeAction(definition)), case.text("name"))
        }
    }

    @Test
    fun rejectsWhatTheRobotRejectsAtTheSamePlace() {
        val unreadable = mutableSetOf<String>()
        val rules = mutableSetOf<ActionRule>()
        for (case in cases("invalid")) {
            val name = case.text("name")
            val definition = read(case)
            if (definition == null) {
                unreadable += name
            } else {
                assertEquals(case.text("path"), definition.problems().firstOrNull()?.path, name)
                definition.problems().mapTo(rules) { it.rule }
            }
        }
        // 型の違いと知らない値は、編集画面では作れない。読む段階で断る
        val shapes =
            setOf("idがない", "長さが文字列", "知らない目", "知らない版", "点のない帯", "tracksがない", "長さが小数", "角度が文字列", "知らない音")
        assertEquals(shapes, unreadable)
        // 例が1つもない決まりは、そろっているか分からない
        assertEquals(ActionRule.entries.toSet(), rules)
    }

    @Test
    fun interpolatesLikeTheRobot() {
        val names = ProtocolVectors.all.keys.filter { it.startsWith("action/") } - "action/definition"
        assertTrue(names.size >= 4)
        var largest = 0.0
        for (name in names) {
            val points =
                vector(name).getValue("points").jsonArray.map { it.jsonObject }.map {
                    ActionPoint.Head(it.getValue("t").jsonPrimitive.int, it.getValue("deg").jsonPrimitive.double)
                }
            for (expected in vector(name).getValue("expected").jsonArray.map { it.jsonObject }) {
                val timeMs = expected.getValue("t").jsonPrimitive.double
                val difference = abs(points.angleAt(timeMs) - expected.getValue("deg").jsonPrimitive.double)
                assertTrue(difference <= 0.001, "$name t=$timeMs: $difference")
                largest = maxOf(largest, difference)
            }
        }
        println("補間の差の最大: $largest 度")
    }
}

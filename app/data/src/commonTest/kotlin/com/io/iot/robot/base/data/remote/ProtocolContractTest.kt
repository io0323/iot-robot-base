package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.drive.DriveCommand
import com.io.iot.robot.base.domain.drive.HeadCommand
import com.io.iot.robot.base.domain.robot.BatteryLevel
import com.io.iot.robot.base.domain.robot.CliffPosition
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.StopReason
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProtocolContractTest {
    private val vectors = ProtocolVectors.all.mapValues { Json.parseToJsonElement(it.value).jsonObject }

    private fun cases(
        name: String,
        kind: String,
    ): List<JsonObject> =
        vectors
            .getValue(name)
            .getValue(kind)
            .jsonArray
            .map { it.jsonObject }

    private fun names(definition: String) =
        vectors.filterValues { it["schema"]?.jsonPrimitive?.content == "ws.schema.json#/defs/$definition" }.keys

    /** null と項目の省略、0 と 0.0 は同じ意味。知らない項目は読み捨ててよい。 */
    private fun meaning(element: JsonElement): Any? =
        when (element) {
            is JsonObject -> (element - "future_field").filterValues { it != JsonNull }.mapValues { meaning(it.value) }
            is JsonArray -> element.map(::meaning)
            is JsonPrimitive -> if (element.isString) element.content else element.doubleOrNull ?: element.content
        }

    private fun <T> checkRoundTrip(
        name: String,
        serializer: KSerializer<T>,
    ) {
        for (case in cases(name, "valid")) {
            val original = case.getValue("message")
            val dto = protocolJson.decodeFromJsonElement(serializer, original)
            val encoded = Json.parseToJsonElement(protocolJson.encodeToString(serializer, dto))
            assertEquals(meaning(original), meaning(encoded), "$name: ${case["name"]}")
        }
    }

    @Test
    fun robotMessagesKeepTheirMeaning() {
        val names = names("robot_message")
        assertEquals(setOf("ws/status", "ws/event", "ws/ack", "ws/pong"), names)
        names.forEach { checkRoundTrip(it, RobotMessage.serializer()) }
    }

    @Test
    fun clientMessagesKeepTheirMeaning() {
        val names = names("client_message")
        assertEquals(10, names.size)
        names.forEach { checkRoundTrip(it, ClientMessage.serializer()) }
    }

    @Test
    fun httpBodiesKeepTheirMeaning() {
        checkRoundTrip("http/info.response", InfoDto.serializer())
        checkRoundTrip("http/error", ErrorDto.serializer())
        checkRoundTrip("http/pair.request", PairRequestDto.serializer())
        checkRoundTrip("http/pair.response", PairResponseDto.serializer())
    }

    @Test
    fun brokenMessagesAreIgnored() {
        val broken = setOf("vがない", "知らないtype", "allowの項目が足りない", "時刻が文字列")
        val checked =
            names("robot_message").flatMap { cases(it, "invalid") }.filter {
                it.getValue("name").jsonPrimitive.content in broken
            }
        assertTrue(checked.isNotEmpty())
        checked.forEach { assertNull(decodeRobotMessage(it.getValue("message").toString()), "${it["name"]}") }
        assertNull(decodeRobotMessage("not json"))
    }

    private fun status(vararg changes: Pair<String, JsonElement>): String {
        val message = cases("ws/status", "valid").first().getValue("message").jsonObject
        return JsonObject(message + changes).toString()
    }

    @Test
    fun unknownValuesBecomeUnknown() {
        val text =
            status(
                "mode" to JsonPrimitive("DANCE"),
                "safety" to JsonPrimitive("FINE"),
                "reasons" to JsonArray(listOf(JsonPrimitive("RESTARTED"), JsonPrimitive("NEW_REASON"))),
                "battery_level" to JsonPrimitive("full"),
                "controller" to JsonPrimitive("robot"),
            )
        val status = assertIs<StatusDto>(assertNotNull(decodeRobotMessage(text))).toDomain()
        assertEquals(Mode.UNKNOWN, status.mode)
        assertEquals(SafetyState.UNKNOWN, status.safety)
        assertEquals(setOf(StopReason.RESTARTED, StopReason.UNKNOWN), status.reasons)
        assertEquals(BatteryLevel.UNKNOWN, status.batteryLevel)
        assertEquals(Controller.OTHER, status.controller)
    }

    @Test
    fun unknownBatteryIsNotZero() {
        val text = status("battery_v" to JsonNull, "battery_level" to JsonPrimitive("unknown"))
        val status = assertIs<StatusDto>(assertNotNull(decodeRobotMessage(text))).toDomain()
        assertNull(status.batteryVolts)
        assertEquals(BatteryLevel.UNKNOWN, status.batteryLevel)
    }

    @Test
    fun cliffPositionsAreOptional() {
        fun cliffs(vararg changes: Pair<String, JsonElement>) =
            assertIs<StatusDto>(assertNotNull(decodeRobotMessage(status(*changes)))).toDomain().cliffs
        // 前の版の本体は送らない。後の版は、知らない位置を送るかもしれない
        assertEquals(emptySet(), cliffs())
        assertEquals(
            setOf(CliffPosition.FRONT_LEFT, CliffPosition.REAR_RIGHT),
            cliffs("cliffs" to JsonArray(listOf("front_left", "rear_right", "middle").map(::JsonPrimitive))),
        )
    }

    @Test
    fun knownValuesAreMapped() {
        val status = assertIs<StatusDto>(assertNotNull(decodeRobotMessage(status()))).toDomain()
        assertEquals(Mode.IDLE, status.mode)
        assertEquals(SafetyState.SAFE_STOP, status.safety)
        assertEquals(setOf(StopReason.RESTARTED), status.reasons)
        assertEquals(BatteryLevel.NORMAL, status.batteryLevel)
        assertEquals(Controller.NONE, status.controller)
        assertEquals(false, status.allow.forward)
        assertNull(status.patrol)
    }

    @Test
    fun commandsAreWrittenAsSpecified() {
        val id = "01JG7Q6V3M8Z4T9K2N5R1W0XYB"
        val messages =
            mapOf(
                "ws/drive" to DriveCommand(linearMps = 0.3, angularRps = -0.5).toDto(seq = 1),
                "ws/head" to HeadCommand(panDeg = -30.0, tiltDeg = 10.0).toDto(seq = 1),
                "ws/control.acquire" to RobotRequest.AcquireControl(id).toDto(),
                "ws/control.release" to RobotRequest.ReleaseControl(id).toDto(),
                "ws/mode.start" to RobotRequest.StartMode(id, Mode.MANUAL).toDto(),
                "ws/mode.stop" to RobotRequest.StopMode(id).toDto(),
                "ws/safety.estop" to RobotRequest.EmergencyStop(id).toDto(),
                "ws/safety.ack" to RobotRequest.AcknowledgeStop(id, setOf(StopReason.RESTARTED)).toDto(),
                "ws/safety.release" to RobotRequest.ReleaseEmergencyStop(id).toDto(),
            )
        for ((name, message) in messages) {
            val expected = cases(name, "valid").first().getValue("message")
            assertEquals(meaning(expected), meaning(Json.parseToJsonElement(encodeClientMessage(message))), name)
        }
        val starts =
            listOf(
                RobotRequest.StartMode(id, Mode.ACTION, actionId = "nod"),
                RobotRequest.StartMode(id, Mode.PATROL, routeRevision = 3),
            )
        val written = starts.map { meaning(Json.parseToJsonElement(encodeClientMessage(it.toDto()))) }
        val expected = cases("ws/mode.start", "valid").map { meaning(it.getValue("message")) }
        assertTrue(expected.containsAll(written), "$written")
    }
}

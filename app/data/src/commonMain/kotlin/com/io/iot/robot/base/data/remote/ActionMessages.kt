package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionPoint
import com.io.iot.robot.base.domain.action.EyePattern
import com.io.iot.robot.base.domain.action.SoundClip
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

private const val SCHEMA = 1

/** アクションの定義。端末の下書きにも同じ書き方を使う。 */
@Serializable
internal data class ActionDto(
    @Serializable(StrictInt::class) val schema: Int,
    val id: String,
    val name: String,
    @SerialName("duration_ms") @Serializable(StrictInt::class) val durationMs: Int,
    val tracks: TracksDto,
)

@Serializable
internal data class TracksDto(
    @SerialName("head.pan") val pan: List<HeadPointDto>? = null,
    @SerialName("head.tilt") val tilt: List<HeadPointDto>? = null,
    val drive: List<DrivePointDto>? = null,
    val eyes: List<EyesPointDto>? = null,
    val sound: List<SoundPointDto>? = null,
)

@Serializable
internal data class HeadPointDto(
    @Serializable(StrictInt::class) val t: Int,
    @Serializable(StrictDouble::class) val deg: Double,
)

@Serializable
internal data class DrivePointDto(
    @Serializable(StrictInt::class) val t: Int,
    @SerialName("linear_mps") @Serializable(StrictDouble::class) val linearMps: Double,
    @SerialName("angular_rps") @Serializable(StrictDouble::class) val angularRps: Double,
)

@Serializable
internal data class EyesPointDto(
    @Serializable(StrictInt::class) val t: Int,
    val pattern: String,
)

@Serializable
internal data class SoundPointDto(
    @Serializable(StrictInt::class) val t: Int,
    val clip: String,
)

/** 本体にある1件。 */
@Serializable
internal data class SavedActionDto(
    @Serializable(StrictInt::class) val revision: Int,
    val definition: ActionDto,
)

/** 保存の要求。省くと、版を知らない端末と見分けられないので、新しいものでも null を必ず送る形にする。 */
@Serializable
internal data class SaveActionDto(
    val revision: JsonPrimitive,
    val definition: ActionDto,
)

/** 1件が読めなくても、ほかを出せるように、1件ずつ読む。 */
@Serializable
internal data class ActionsResponseDto(
    val actions: List<JsonElement>,
)

/** 知らない版、知らない値、点のない帯は、例外にする。別の動きとして読まない。 */
internal fun ActionDto.toDomain(): ActionDefinition {
    if (schema != SCHEMA || tracks.all().any { it.isEmpty() }) {
        throw SerializationException("unsupported action")
    }
    return ActionDefinition(
        id = id,
        name = name,
        durationMs = durationMs,
        pan = tracks.pan?.map { ActionPoint.Head(it.t, it.deg) },
        tilt = tracks.tilt?.map { ActionPoint.Head(it.t, it.deg) },
        drive = tracks.drive?.map { ActionPoint.Drive(it.t, it.linearMps, it.angularRps) },
        eyes = tracks.eyes?.map { ActionPoint.Eyes(it.t, known<EyePattern>(it.pattern)) },
        sound = tracks.sound?.map { ActionPoint.Sound(it.t, known<SoundClip>(it.clip)) },
    )
}

private fun TracksDto.all(): List<List<*>> = listOfNotNull(pan, tilt, drive, eyes, sound)

private inline fun <reified T : Enum<T>> known(name: String): T =
    enumValues<T>().firstOrNull { it.name.lowercase() == name } ?: throw SerializationException("unknown value")

internal fun ActionDefinition.toDto() =
    ActionDto(
        schema = SCHEMA,
        id = id,
        name = name,
        durationMs = durationMs,
        tracks =
            TracksDto(
                pan = pan?.map { HeadPointDto(it.timeMs, it.deg) },
                tilt = tilt?.map { HeadPointDto(it.timeMs, it.deg) },
                drive = drive?.map { DrivePointDto(it.timeMs, it.linearMps, it.angularRps) },
                eyes = eyes?.map { EyesPointDto(it.timeMs, it.pattern.name.lowercase()) },
                sound = sound?.map { SoundPointDto(it.timeMs, it.clip.name.lowercase()) },
            ),
    )

internal fun encodeSave(
    definition: ActionDefinition,
    revision: Int?,
): String = protocolJson.encodeToString(SaveActionDto(JsonPrimitive(revision), definition.toDto()))

internal fun decodeAction(text: String): ActionDefinition = protocolJson.decodeFromString<ActionDto>(text).toDomain()

internal fun encodeAction(definition: ActionDefinition): String =
    protocolJson.encodeToString(ActionDto.serializer(), definition.toDto())

/** 引用符で囲んだ数を、数として読まない。本体の検証にそろえる。 */
private fun Decoder.number(): String {
    val element = (this as JsonDecoder).decodeJsonElement()
    if (element !is JsonPrimitive || element.isString) {
        throw SerializationException("not a number")
    }
    return element.content
}

internal object StrictInt : KSerializer<Int> {
    override val descriptor = PrimitiveSerialDescriptor("StrictInt", PrimitiveKind.INT)

    override fun deserialize(decoder: Decoder): Int =
        decoder.number().toIntOrNull() ?: throw SerializationException("not an integer")

    override fun serialize(
        encoder: Encoder,
        value: Int,
    ) = encoder.encodeInt(value)
}

internal object StrictDouble : KSerializer<Double> {
    override val descriptor = PrimitiveSerialDescriptor("StrictDouble", PrimitiveKind.DOUBLE)

    override fun deserialize(decoder: Decoder): Double =
        decoder.number().toDoubleOrNull() ?: throw SerializationException("not a number")

    override fun serialize(
        encoder: Encoder,
        value: Double,
    ) = encoder.encodeDouble(value)
}

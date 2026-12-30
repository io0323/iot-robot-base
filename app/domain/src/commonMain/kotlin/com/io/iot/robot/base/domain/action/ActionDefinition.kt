package com.io.iot.robot.base.domain.action

enum class EyePattern { NORMAL, HAPPY, ALERT, SLEEPY, BLINK, OFF }

enum class SoundClip { BEEP_OK, BEEP_ALERT, BEEP_ERROR, MELODY_HAPPY, MELODY_SLEEP }

/** 帯。key は、通信と検証の場所で使う名前。 */
enum class ActionTrack(
    val key: String,
) {
    PAN("head.pan"),
    TILT("head.tilt"),
    DRIVE("drive"),
    EYES("eyes"),
    SOUND("sound"),
}

/** 帯の上の点。timeMs は、アクションの始まりからの時刻。 */
sealed interface ActionPoint {
    val timeMs: Int

    data class Head(
        override val timeMs: Int,
        val deg: Double,
    ) : ActionPoint

    data class Drive(
        override val timeMs: Int,
        val linearMps: Double,
        val angularRps: Double,
    ) : ActionPoint

    data class Eyes(
        override val timeMs: Int,
        val pattern: EyePattern,
    ) : ActionPoint

    data class Sound(
        override val timeMs: Int,
        val clip: SoundClip,
    ) : ActionPoint
}

internal fun ActionPoint.at(timeMs: Int): ActionPoint =
    when (this) {
        is ActionPoint.Head -> copy(timeMs = timeMs)
        is ActionPoint.Drive -> copy(timeMs = timeMs)
        is ActionPoint.Eyes -> copy(timeMs = timeMs)
        is ActionPoint.Sound -> copy(timeMs = timeMs)
    }

/**
 * アクションの定義。編集の途中では、検証に合格しない値も持つ。
 *
 * 帯が null なら、その帯はない。点のない帯（空の一覧）とは区別する。
 */
data class ActionDefinition(
    val id: String,
    val name: String,
    val durationMs: Int,
    val pan: List<ActionPoint.Head>? = null,
    val tilt: List<ActionPoint.Head>? = null,
    val drive: List<ActionPoint.Drive>? = null,
    val eyes: List<ActionPoint.Eyes>? = null,
    val sound: List<ActionPoint.Sound>? = null,
) {
    val drives: Boolean get() = drive != null

    fun points(track: ActionTrack): List<ActionPoint> =
        when (track) {
            ActionTrack.PAN -> pan
            ActionTrack.TILT -> tilt
            ActionTrack.DRIVE -> drive
            ActionTrack.EYES -> eyes
            ActionTrack.SOUND -> sound
        }.orEmpty()

    /** 点がなくなった帯は、帯ごとなくす。点のない帯は、本体が受け付けない。 */
    internal fun with(
        track: ActionTrack,
        points: List<ActionPoint>,
    ): ActionDefinition =
        when (track) {
            ActionTrack.PAN -> copy(pan = points.of())
            ActionTrack.TILT -> copy(tilt = points.of())
            ActionTrack.DRIVE -> copy(drive = points.of())
            ActionTrack.EYES -> copy(eyes = points.of())
            ActionTrack.SOUND -> copy(sound = points.of())
        }

    private inline fun <reified T : ActionPoint> List<ActionPoint>.of(): List<T>? =
        map { it as T }.takeIf { it.isNotEmpty() }
}

/** 本体にある定義と、その版と、標準の5種（変更も削除もできない）かどうか。 */
data class SavedAction(
    val definition: ActionDefinition,
    val revision: Int,
    val builtin: Boolean,
)

/** 通信には「標準か」の項目がないので、決まった id で見分ける。 */
val BUILTIN_ACTION_IDS: Set<String> = setOf("nod", "shake", "joy", "warn", "sleep")

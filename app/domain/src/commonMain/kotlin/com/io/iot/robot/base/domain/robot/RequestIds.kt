package com.io.iot.robot.base.domain.robot

import kotlin.random.Random
import kotlin.time.Clock

fun interface RequestIds {
    fun next(): String
}

/** ULID。同じミリ秒の中の順番は保証しない。 */
class UlidRequestIds(
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val random: Random = Random.Default,
) : RequestIds {
    override fun next(): String {
        val time = nowMs()
        return buildString(TIME_CHARS + RANDOM_CHARS) {
            for (index in TIME_CHARS - 1 downTo 0) {
                append(ALPHABET[(time shr (index * BITS) and MASK).toInt()])
            }
            repeat(RANDOM_CHARS) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        }
    }

    private companion object {
        const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        const val TIME_CHARS = 10
        const val RANDOM_CHARS = 16
        const val BITS = 5
        const val MASK = 31L
    }
}

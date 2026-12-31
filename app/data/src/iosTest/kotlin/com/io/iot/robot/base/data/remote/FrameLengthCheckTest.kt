package com.io.iot.robot.base.data.remote

import kotlin.test.Test
import kotlin.test.assertEquals

class FrameLengthCheckTest {
    private val response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n\r\n".encodeToByteArray()

    private fun longHeader(length: Long) =
        byteArrayOf(0x82.toByte(), 127) +
            ByteArray(Long.SIZE_BYTES) { (length shr (Long.SIZE_BITS - Byte.SIZE_BITS * (it + 1))).toByte() }

    /** 中身が見出しに見える形でも、長さと取り違えない。 */
    private val good =
        response +
            byteArrayOf(0x81.toByte(), 3, 127, -1, -1) +
            byteArrayOf(0x82.toByte(), 126, 1, 0) + ByteArray(256) { -1 } +
            longHeader(300) + ByteArray(300) { 127 } +
            byteArrayOf(0x89.toByte(), 0)

    /** 届いた分を [size] バイトずつ渡し、渡してよいとされた合計を返す。 */
    private fun accepted(
        bytes: ByteArray,
        size: Int,
    ): Int {
        val check = FrameLengthCheck()
        var total = 0
        for (part in bytes.toList().chunked(size)) {
            val accepted = check.accepted(part.toByteArray())
            total += accepted
            if (accepted < part.size) break
        }
        return total
    }

    @Test
    fun passesOrdinaryFramesHoweverTheyAreCut() {
        for (size in listOf(1, 2, 3, 7, 64, good.size)) assertEquals(good.size, accepted(good, size), "$size")
    }

    @Test
    fun stopsAtANegativeLengthHoweverItIsCut() {
        for (length in listOf(Long.MIN_VALUE, Long.MIN_VALUE + Int.MAX_VALUE, -1L)) {
            val bytes = good + longHeader(length)
            for (size in listOf(1, 2, 3, 7, 64, bytes.size + 5)) {
                assertEquals(bytes.size - 1, accepted(bytes + ByteArray(5), size), "$length $size")
            }
        }
    }
}

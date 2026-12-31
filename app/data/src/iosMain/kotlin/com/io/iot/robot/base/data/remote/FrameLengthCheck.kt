package com.io.iot.robot.base.data.remote

private const val LENGTH_MASK = 0x7f
private const val MASKED = 0x80
private const val BYTE = 0xff
private const val SHORT_LENGTH = 126
private const val LONG_LENGTH = 127
private const val MASK_BYTES = 4
private const val HEADER_BYTES = 14

/**
 * WebSocket のフレームの長さが、負の数になっていないかを調べる。
 *
 * Ktor の上限は符号付きで比べるので、いちばん上のビットが立った長さは上限を通り抜け、下の32ビットの分を読もうとする。
 * 届いた順に渡す。つなぐときの応答（空の行まで）は調べない。
 */
internal class FrameLengthCheck {
    private var inResponse = true
    private var lineIsEmpty = false
    private val header = ByteArray(HEADER_BYTES)
    private var headerSize = 0
    private var payloadLeft = 0L

    /** 渡してよいバイト数。全部より少なければ、その先は読まない。 */
    fun accepted(bytes: ByteArray): Int {
        var at = 0
        while (at < bytes.size) {
            when {
                inResponse -> {
                    readResponse(bytes[at++])
                }

                payloadLeft > 0 -> {
                    val size = minOf(payloadLeft, (bytes.size - at).toLong())
                    payloadLeft -= size
                    at += size.toInt()
                }

                else -> {
                    header[headerSize++] = bytes[at]
                    if (!readHeader()) return at
                    at++
                }
            }
        }
        return at
    }

    private fun readResponse(byte: Byte) {
        when (byte.toInt().toChar()) {
            '\n' -> {
                inResponse = !lineIsEmpty
                lineIsEmpty = true
            }

            '\r' -> {}

            else -> {
                lineIsEmpty = false
            }
        }
    }

    /** 負の長さなら false。 */
    private fun readHeader(): Boolean {
        if (headerSize < 2) return true
        val second = header[1].toInt()
        val short = second and LENGTH_MASK
        val lengthBytes =
            when (short) {
                SHORT_LENGTH -> Short.SIZE_BYTES
                LONG_LENGTH -> Long.SIZE_BYTES
                else -> 0
            }
        val maskBytes = if (second and MASKED != 0) MASK_BYTES else 0
        if (headerSize < 2 + lengthBytes + maskBytes) return true
        val length =
            if (lengthBytes == 0) {
                short.toLong()
            } else {
                (0 until lengthBytes).fold(0L) { sum, i ->
                    (sum shl Byte.SIZE_BITS) or (header[2 + i].toInt() and BYTE).toLong()
                }
            }
        headerSize = 0
        payloadLeft = length
        return length >= 0
    }
}

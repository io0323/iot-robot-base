package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.robot.RobotConstants.Protocol
import com.io.iot.robot.base.domain.robot.RobotConstants.Video
import com.io.iot.robot.base.domain.robot.VideoFrame

private const val SEQUENCE_AT = 4
private const val CAPTURED_AT = 8

internal data class ImageSize(
    val width: Int,
    val height: Int,
)

/** 見出しと JPEG に分ける。知らない版や、壊れた1枚は null。 */
internal fun decodeVideoFrame(bytes: ByteArray): VideoFrame? {
    val header = Protocol.VIDEO_HEADER_BYTES
    val hasImage = bytes.size > header + 1 && bytes.size <= Video.MAX_FRAME_BYTES
    if (!hasImage || bytes.unsigned(0, 1) != Protocol.VERSION.toLong() || !bytes.isMarker(header, START_OF_IMAGE)) {
        return null
    }
    return VideoFrame(
        sequence = bytes.unsigned(SEQUENCE_AT, CAPTURED_AT - SEQUENCE_AT),
        capturedAtMs = bytes.unsigned(CAPTURED_AT, header - CAPTURED_AT),
        jpeg = bytes.copyOfRange(header, bytes.size),
    )
}

/** 復号してよい大きさか。小さなファイルでも、縦横が大きければ、復号でメモリーを使い切る。 */
internal fun VideoFrame.fits(): Boolean {
    val size = jpegSize(jpeg) ?: return false
    return size.width in 1..Video.MAX_WIDTH_PX && size.height in 1..Video.MAX_HEIGHT_PX
}

private const val MARKER = 0xFF
private const val START_OF_IMAGE = 0xD8
private const val END_OF_IMAGE = 0xD9
private const val START_OF_SCAN = 0xDA
private const val TEMPORARY = 0x01
private val RESTARTS = 0xD0..0xD7

/** 大きさの書いてある区切り。C4、C8、CC は、同じ並びの中の別のもの。 */
private val FRAME_HEADERS = (0xC0..0xCF) - setOf(0xC4, 0xC8, 0xCC)

/** 復号せずに、見出しから大きさを読む。読めなければ null。 */
internal fun jpegSize(jpeg: ByteArray): ImageSize? {
    var at = 2
    while (at + 1 < jpeg.size) {
        if (jpeg.unsigned(at, 1) != MARKER.toLong()) return null
        when (val marker = jpeg.unsigned(at + 1, 1).toInt()) {
            // 区切りの前の詰め物
            MARKER -> {
                at++
            }

            TEMPORARY, in RESTARTS -> {
                at += 2
            }

            START_OF_SCAN, END_OF_IMAGE -> {
                return null
            }

            else -> {
                if (at + 9 > jpeg.size) return null
                if (marker in FRAME_HEADERS) {
                    return ImageSize(
                        height = jpeg.unsigned(at + 5, 2).toInt(),
                        width = jpeg.unsigned(at + 7, 2).toInt(),
                    )
                }
                val length = jpeg.unsigned(at + 2, 2).toInt()
                if (length < 2) return null
                at += 2 + length
            }
        }
    }
    return null
}

private fun ByteArray.isMarker(
    at: Int,
    marker: Int,
) = unsigned(at, 1) == MARKER.toLong() && unsigned(at + 1, 1) == marker.toLong()

/** ビッグエンディアンの整数。 */
private fun ByteArray.unsigned(
    at: Int,
    count: Int,
): Long = (at until at + count).fold(0L) { value, index -> (value shl 8) or (this[index].toLong() and 0xFF) }

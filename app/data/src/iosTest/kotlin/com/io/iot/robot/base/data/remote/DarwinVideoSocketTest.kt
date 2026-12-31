package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.robot.RobotConstants.Video
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DarwinVideoSocketTest {
    @Volatile
    private var sentFrames = 0

    private fun withSocket(
        serve: suspend Exchange.() -> Unit,
        check: suspend (VideoSocket) -> Unit,
    ) = runBlocking {
        val server =
            TestServer {
                upgrade()
                serve()
            }
        try {
            check(DarwinVideoSocketFactory().open(Endpoint("127.0.0.1", server.port), AccessToken("t0ken")))
        } finally {
            server.close()
        }
    }

    /** 読む前に閉じられても、断られた理由を失うと、つなぎ直しを繰り返す。 */
    @Test
    fun keepsTheFramesAndTheCodeWhenReadLate() =
        withSocket({
            repeat(FRAMES) { sendText("frame $it") }
            sendClose(4401)
        }) { socket ->
            repeat(FRAMES) {
                delay(READ_DELAY_MS)
                assertEquals("frame $it", socket.receive()?.decodeToString())
            }
            assertNull(socket.receive())
            assertEquals(4401, socket.closeCode())
        }

    /** 溜め続けると、メモリを使い切り、古い画像を見せる。止めている間に届いたものと、閉じたコードは失わない。 */
    @Test
    fun theSenderWaitsWhileNobodyReads() =
        withSocket({
            repeat(MANY_FRAMES) {
                sendBinary(ByteArray(Video.MAX_FRAME_BYTES) { _ -> it.toByte() })
                sentFrames = it + 1
            }
            sendClose(4401)
        }) { socket ->
            assertFrame(0, socket.receive())
            val stoppedAt = withTimeout(STOP_TIMEOUT_MS) { framesWhenStopped() }
            assertTrue(stoppedAt < MANY_FRAMES, "全部を受け取った")
            delay(STILL_MS)
            assertEquals(stoppedAt, sentFrames, "読んでいないのに、続けて送れた")

            for (index in 1 until MANY_FRAMES) assertFrame(index, socket.receive())
            assertNull(socket.receive())
            assertEquals(4401, socket.closeCode())
        }

    private suspend fun framesWhenStopped(): Int {
        while (true) {
            val before = sentFrames
            delay(STILL_MS)
            if (before == sentFrames) return before
        }
    }

    private fun assertFrame(
        index: Int,
        frame: ByteArray?,
    ) {
        assertEquals(Video.MAX_FRAME_BYTES, frame?.size)
        assertTrue(frame!!.all { it == index.toByte() }, "$index 番目と違う")
    }

    /** 見出しだけを送り、つないだままにする。中身を待つなら、ここで止まる。 */
    @Test
    fun aTooLongHeaderIsACut() {
        val lengths =
            listOf(Video.MAX_FRAME_BYTES + 1L, Int.MAX_VALUE + 1L, Long.MAX_VALUE) +
                // いちばん上のビットが立ったもの
                listOf(Long.MIN_VALUE, Long.MIN_VALUE + Int.MAX_VALUE, -1L)
        for (length in lengths) {
            val told = CompletableDeferred<Int?>()
            withSocket({
                sendText("last")
                sendLongHeader(length)
                try {
                    told.complete(awaitClose())
                } catch (_: IOException) {
                    told.complete(null)
                }
                awaitCancellation()
            }) { socket ->
                assertEquals("last", socket.receive()?.decodeToString())
                assertEquals(listOf(null), withTimeoutOrNull(NOTICE_MS) { listOf(socket.receive()) }, "長さ $length")
                assertNull(socket.closeCode())
                // 本体に、操縦の正常な終わりと伝えない
                assertNotEquals(1000, withTimeout(NOTICE_MS) { told.await() })
            }
        }
    }

    private companion object {
        const val FRAMES = 3
        const val READ_DELAY_MS = 200L
        const val MANY_FRAMES = 100
        const val STILL_MS = 500L
        const val STOP_TIMEOUT_MS = 10_000L
        const val NOTICE_MS = 1000L
    }
}

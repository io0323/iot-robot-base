package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.data.appControlSockets
import com.io.iot.robot.base.domain.pairing.AccessToken
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.TimeSource

/**
 * 切れ方を取り違えないことを、本物の WebSocket の部品で確かめる。
 *
 * 正常な切断と通信断では、本体の止まり方が違う。
 */
class SocketCloseTest {
    private val sockets = appControlSockets()
    private var server: TestServer? = null

    @AfterTest
    fun close() {
        server?.close()
    }

    private suspend fun open(serve: suspend Exchange.() -> Unit): ControlSocket {
        server?.close()
        val current =
            TestServer {
                upgrade()
                serve()
            }
        server = current
        return sockets.open(Endpoint("127.0.0.1", current.port), AccessToken("t0ken"))
    }

    @Test
    fun keepsTheCodeOfTheRobot() =
        runBlocking {
            for (code in listOf(1000, 4401, 4408, 4409, 4413, 4429)) {
                val socket =
                    open {
                        sendText("last")
                        sendClose(code)
                        awaitClose()
                    }
                // 閉じる直前に届いたものも、失わない
                assertEquals("last", socket.receive())
                assertNull(socket.receive())
                assertEquals(code, socket.closeCode())
            }
        }

    /** 本体が、続けて送ってすぐに閉じても、順番どおりに全部読める。 */
    @Test
    fun keepsWhatArrivedJustBeforeTheClose() =
        runBlocking {
            repeat(BURST_TIMES) {
                val socket =
                    open {
                        repeat(BURST) { sendText("$it") }
                        sendClose(4401)
                        awaitClose()
                    }
                assertEquals(List(BURST) { "$it" }, List(BURST) { socket.receive() })
                assertNull(socket.receive())
                assertEquals(4401, socket.closeCode())
            }
        }

    @Test
    fun aCutIsNotANormalClose() =
        runBlocking {
            val socket = open { sendText("last") }
            assertEquals("last", socket.receive())
            // 気づくのが遅れると、つながっているように見え続ける
            assertEquals(listOf(null), withTimeoutOrNull(1000) { listOf(socket.receive()) })
            assertNull(socket.closeCode())
        }

    @Test
    fun tellsTheRobotANormalClose() =
        runBlocking {
            // 送ってすぐに切ると届かないことがあるので、繰り返して、届いたものを数える
            val results = mutableListOf<String>()
            repeat(CLOSE_TIMES) {
                val received = CompletableDeferred<String>()
                val socket =
                    open {
                        try {
                            received.complete(awaitClose().toString())
                            sendClose(1000)
                        } catch (cut: IOException) {
                            received.complete("切れた：${cut::class.simpleName}")
                        }
                    }
                socket.send("a")
                val start = TimeSource.Monotonic.markNow()
                socket.close(1000)
                val tookMs = start.elapsedNow().inWholeMilliseconds
                val result = withTimeoutOrNull(1000) { received.await() } ?: "届かない"
                results += if (result == "1000") result else "$result（閉じるまで $tookMs ms）"
            }
            assertEquals(mapOf("1000" to CLOSE_TIMES), results.groupingBy { it }.eachCount())
        }

    /** 映像は、カメラが止まると何も届かない。つながったままなら、切れたとみなさない。 */
    @Test
    fun aQuietConnectionStaysOpen() =
        runBlocking {
            val socket =
                open {
                    delay(QUIET_MS)
                    sendText("late")
                    awaitCancellation()
                }
            assertEquals("late", socket.receive())
        }

    private companion object {
        /** つなぐときの制限時間（5秒）より長くする。 */
        const val QUIET_MS = 6000L
        const val CLOSE_TIMES = 100
        const val BURST = 10
        const val BURST_TIMES = 30
    }
}

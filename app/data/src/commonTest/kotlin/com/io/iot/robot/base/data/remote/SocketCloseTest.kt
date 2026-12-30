package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.data.appControlSockets
import com.io.iot.robot.base.domain.pairing.AccessToken
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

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

    @Test
    fun aCutIsNotANormalClose() =
        runBlocking {
            val socket = open { sendText("last") }
            assertEquals("last", socket.receive())
            assertNull(socket.receive())
            assertNull(socket.closeCode())
        }

    @Test
    fun tellsTheRobotANormalClose() =
        runBlocking {
            // 送ってすぐに切ると届かないことがあるので、繰り返して確かめる
            repeat(CLOSE_TIMES) { time ->
                val received = CompletableDeferred<Int>()
                val socket =
                    open {
                        received.complete(awaitClose())
                        sendClose(1000)
                    }
                socket.send("a")
                socket.close(1000)
                assertEquals(1000, withTimeoutOrNull(1000) { received.await() }, "$time")
            }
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
        const val CLOSE_TIMES = 20
    }
}

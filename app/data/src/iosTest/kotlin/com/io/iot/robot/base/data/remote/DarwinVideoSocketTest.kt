package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.pairing.AccessToken
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DarwinVideoSocketTest {
    /** 古い画像を溜めない。読む前に閉じられても、断られた理由を失うと、つなぎ直しを繰り返す。 */
    @Test
    fun keepsTheNewestAndTheCodeWhenReadLate() =
        runBlocking {
            val server =
                TestServer {
                    upgrade()
                    repeat(FRAMES) { sendText("frame $it") }
                    sendClose(4401)
                }
            try {
                val socket =
                    DarwinVideoSocketFactory().open(Endpoint("127.0.0.1", server.port), AccessToken("t0ken"))
                delay(READ_DELAY_MS)
                assertEquals("frame ${FRAMES - 1}", socket.receive()?.decodeToString())
                assertNull(socket.receive())
                assertEquals(4401, socket.closeCode())
            } finally {
                server.close()
            }
        }

    private companion object {
        const val FRAMES = 3
        const val READ_DELAY_MS = 200L
    }
}

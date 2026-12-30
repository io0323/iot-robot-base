package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.pairing.HomeAddress
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.patrol.Route
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotError
import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 途中で切れる応答も作れるように、ソケットへ直接書く。 */
class PatrolHttpTest {
    private val server = ServerSocket(0)
    private val received = mutableListOf<String>()

    /** 応答の、行と見出し。見出しの長さと中身がずれたものも作る。 */
    @Volatile
    private var head = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n"

    @Volatile
    private var body = ByteArray(0)

    /** 書いた量。大きすぎるものを読み切っていないことを確かめる。 */
    @Volatile
    private var written = 0L

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use {
                    val reader = it.getInputStream().bufferedReader()
                    val lines = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                    val length =
                        lines.firstNotNullOfOrNull { line ->
                            line.lowercase().removePrefix("content-length: ").toIntOrNull()
                        }
                    val sent = CharArray(length ?: 0).also { chars -> reader.read(chars) }
                    received += (lines + sent.concatToString()).joinToString("\n")
                    runCatching {
                        val output = it.getOutputStream()
                        output.write("${head}Connection: close\r\n\r\n".toByteArray())
                        body.asList().chunked(CHUNK).forEach { part ->
                            output.write(part.toByteArray())
                            written += part.size
                        }
                        output.flush()
                    }
                }
            }
        }
    }

    private val tokens =
        object : TokenStore {
            override suspend fun load(robotId: String) = Result.success(AccessToken("t0ken"))

            override suspend fun save(
                robotId: String,
                token: AccessToken,
            ) = Result.success(Unit)

            override suspend fun remove(robotId: String) = Result.success(Unit)
        }
    private val client = createRobotHttpClient()

    private fun api(
        address: String = "127.0.0.1",
        maxPhotoBytes: Int = 1000,
    ) = PatrolHttpApi(
        RobotHttp(client, Endpoints({ listOf(address) }, HomeAddress(allowDevelopment = true))),
        tokens,
        maxPhotoBytes = maxPhotoBytes,
    )

    private val robot = PairedRobot("robot-1", "ロボット", "robot.local", server.localPort)

    private fun answer(
        status: String,
        text: String,
    ) {
        body = text.toByteArray()
        head = "HTTP/1.1 $status\r\nContent-Length: ${body.size}\r\n"
    }

    @AfterTest
    fun close() {
        server.close()
        client.close()
    }

    @Test
    fun readsAWholePhoto() =
        runBlocking {
            body = ByteArray(1000) { it.toByte() }
            head = "HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n"
            assertContentEquals(body, api().photo(robot, "photo-1").getOrThrow())
            assertTrue(received.single().startsWith("GET /v1/photos/photo-1 HTTP/1.1"))
            assertTrue("Authorization: Bearer t0ken" in received.single())
        }

    /** P4b-08。 */
    @Test
    fun aPhotoCutHalfwayIsAFailure() =
        runBlocking {
            body = ByteArray(500)
            head = "HTTP/1.1 200 OK\r\nContent-Length: 900\r\n"
            assertEquals(RobotError.NOT_CONNECTED, api().photo(robot, "photo-1").robotError)
        }

    @Test
    fun aLargePhotoIsRefusedBeforeReadingItAll() =
        runBlocking {
            body = ByteArray(50_000_000)
            // 長さを偽っていなければ、中身を読まずに断る。書いていなければ、上限まで読んで断る
            for (length in listOf("Content-Length: ${body.size}\r\n", "")) {
                written = 0
                head = "HTTP/1.1 200 OK\r\n$length"
                assertEquals(RobotError.INVALID_REQUEST, api().photo(robot, "photo-1").robotError)
                assertTrue(written < body.size, "$written bytes")
            }
        }

    @Test
    fun photosAreNotSentOutsideTheHome() =
        runBlocking {
            assertEquals(RobotError.ADDRESS_NOT_ALLOWED, api(address = "8.8.8.8").photo(robot, "photo-1").robotError)
            for (id in listOf("../runs", "a/b", "", "a?b")) {
                assertEquals(RobotError.INVALID_REQUEST, api().photo(robot, id).robotError)
                assertEquals(RobotError.INVALID_REQUEST, api().run(robot, id).robotError)
                assertEquals(RobotError.INVALID_REQUEST, api().runs(robot, id).robotError)
            }
            assertEquals(emptyList(), received)
        }

    @Test
    fun failuresKeepTheReasonWithoutTheContents() =
        runBlocking {
            for (error in listOf(RobotError.REVISION_CONFLICT, RobotError.INVALID_STATE)) {
                answer("409 Conflict", """{"code":"$error","message":"t0ken"}""")
                val results =
                    listOf(api().save(robot, Route.EMPTY), api().photo(robot, "p"), api().deleteAll(robot))
                for (result in results) {
                    assertEquals(error, result.robotError)
                    assertFalse("t0ken" in result.exceptionOrNull()!!.stackTraceToString())
                }
            }
            answer("404 Not Found", "x".repeat(100_000))
            assertEquals(RobotError.UNKNOWN, api().photo(robot, "p").robotError)
        }

    @Test
    fun readsTheRouteAndTheHistory() =
        runBlocking {
            answer("200 OK", """{"revision":3}""")
            assertEquals(3, api().save(robot, Route.EMPTY).getOrThrow())
            assertTrue(received.last().endsWith("""{"revision":0,"home":null,"waypoints":[]}"""))
            answer("200 OK", """{"revision":3,"home":null,"waypoints":[]}""")
            assertEquals(Route.EMPTY.copy(revision = 3), api().load(robot).getOrThrow())
            answer("200 OK", """{"runs":[],"next":null}""")
            assertEquals(emptyList(), api().runs(robot, "r1").getOrThrow().runs)
            assertTrue(received.last().startsWith("GET /v1/runs?limit=50&before=r1 "))
            answer("200 OK", """{"deleted":2}""")
            assertTrue(api().deleteAll(robot).isSuccess)
            assertTrue(received.last().startsWith("DELETE /v1/runs "))
        }

    private companion object {
        const val CHUNK = 65_536
    }
}

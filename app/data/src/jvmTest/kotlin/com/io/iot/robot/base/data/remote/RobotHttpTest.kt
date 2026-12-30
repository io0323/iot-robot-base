package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionPoint
import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.pairing.HomeAddress
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotError
import com.io.iot.robot.base.domain.robot.robotFailure
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 本物の HTTP の部品で、転送先やログへ秘密の値が漏れないことを確かめる。 */
class RobotHttpTest {
    private val received = mutableListOf<String>()
    private val bodies = mutableListOf<String>()
    private var status = 200
    private var body = ""
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                received +=
                    "${exchange.requestMethod} ${exchange.requestURI} ${exchange.requestHeaders.getFirst(
                        "Authorization",
                    )}"
                bodies += exchange.requestBody.readBytes().decodeToString()
                exchange.responseHeaders.add("Location", "http://127.0.0.1:${address.port}/elsewhere")
                exchange.sendResponseHeaders(
                    status,
                    body
                        .toByteArray()
                        .size
                        .toLong()
                        .let { if (it == 0L) -1 else it },
                )
                exchange.responseBody.use { it.write(body.toByteArray()) }
            }
            start()
        }
    private val port = server.address.port
    private val client = createRobotHttpClient()

    private fun api(
        development: Boolean = true,
        addresses: List<String> = listOf("127.0.0.1"),
    ) = PairingHttpApi(RobotHttp(client, Endpoints({ addresses }, HomeAddress(development))))

    private val robot = PairedRobot("robot-1", "ロボット", "robot.local", port)
    private val action = ActionDefinition("wave", "手を振る", 1000, pan = listOf(ActionPoint.Head(0, 10.5)))

    private fun actions(
        development: Boolean = true,
        token: Result<AccessToken> = Result.success(AccessToken("t0ken")),
    ) = ActionHttpApi(
        RobotHttp(client, Endpoints({ listOf("127.0.0.1") }, HomeAddress(development))),
        object : TokenStore {
            override suspend fun load(robotId: String) = token

            override suspend fun save(
                robotId: String,
                token: AccessToken,
            ) = Result.success(Unit)

            override suspend fun remove(robotId: String) = Result.success(Unit)
        },
    )

    @Test
    fun readsAndWritesActions() =
        runBlocking {
            val nod = encodeAction(action.copy(id = "nod"))
            val future = """{"revision":3,"definition":{"schema":2,"id":"future"}}"""
            val wave = """{"revision":2,"definition":${encodeAction(action)}}"""
            body = """{"actions":[{"revision":1,"definition":$nod},$wave,$future]}"""
            val list = actions().list(robot).getOrThrow()
            assertEquals(listOf("nod" to true, "wave" to false), list.actions.map { it.definition.id to it.builtin })
            assertEquals(listOf(1, 2), list.actions.map { it.revision })
            assertEquals(1, list.unreadable)

            body = ""
            assertTrue(actions().save(robot, action, revision = null).isSuccess)
            // 新しいものでも、項目を省かずに null を送る
            assertEquals("""{"revision":null,"definition":${encodeAction(action)}}""", bodies.last())
            assertTrue(actions().save(robot, action, revision = 2).isSuccess)
            assertEquals("""{"revision":2,"definition":${encodeAction(action)}}""", bodies.last())
            assertTrue(actions().delete(robot, "wave").isSuccess)
            assertEquals(
                listOf(
                    "GET /v1/actions",
                    "PUT /v1/actions/wave",
                    "PUT /v1/actions/wave",
                    "DELETE /v1/actions/wave",
                ).map { "$it Bearer t0ken" },
                received,
            )
        }

    @Test
    fun actionFailuresKeepTheReason() =
        runBlocking {
            status = 409
            for (error in listOf(RobotError.ACTION_LIMIT, RobotError.ACTIONS_TOO_LARGE, RobotError.ACTION_IN_USE)) {
                body = """{"code":"$error","message":""}"""
                assertEquals(error, actions().save(robot, action, revision = 1).robotError)
            }
            body = """{"code":"REVISION_CONFLICT","message":"t0ken"}"""
            val refused = actions().save(robot, action, revision = 1)
            assertEquals(RobotError.REVISION_CONFLICT, refused.robotError)
            assertFalse("t0ken" in refused.exceptionOrNull()!!.stackTraceToString())
            status = 200
            body = "[]"
            assertEquals(RobotError.UNKNOWN, actions().list(robot).robotError)
        }

    @Test
    fun actionsAreNotSentWhenTheyShouldNotBe() =
        runBlocking {
            assertEquals(RobotError.INVALID_REQUEST, actions().delete(robot, "../clients/self").robotError)
            assertEquals(RobotError.ADDRESS_NOT_ALLOWED, actions(development = false).list(robot).robotError)
            val noToken = actions(token = robotFailure(RobotError.SECRET_UNREADABLE))
            assertEquals(RobotError.SECRET_UNREADABLE, noToken.list(robot).robotError)
            assertTrue(received.isEmpty())
        }

    @AfterTest
    fun stop() {
        client.close()
        server.stop(0)
    }

    @Test
    fun doesNotFollowRedirects() =
        runBlocking {
            for (code in listOf(301, 302, 307, 308)) {
                received.clear()
                status = code
                assertEquals(RobotError.UNKNOWN, api().unpair("robot.local", port, AccessToken("t0ken")).robotError)
                assertEquals(listOf("DELETE /v1/clients/self Bearer t0ken"), received)
            }
            received.clear()
            assertFailsWith<Exception> {
                KtorControlSocketFactory(client).open(Endpoint("127.0.0.1", port), AccessToken("t0ken"))
            }
            assertEquals(listOf("GET /v1/control Bearer t0ken"), received)
        }

    @Test
    fun failuresDoNotContainSecrets() =
        runBlocking {
            status = 200
            body = """{"client_id":"c","token":["s3cret-token"]}"""
            val broken = api().pair("robot.local", port, "s3cret", "端末")
            assertEquals(RobotError.UNKNOWN, broken.robotError)
            assertFalse("s3cret" in broken.exceptionOrNull()!!.stackTraceToString())
            val socketError =
                assertFailsWith<Exception> {
                    KtorControlSocketFactory(client).open(Endpoint("127.0.0.1", port), AccessToken("t0ken"))
                }
            assertFalse("t0ken" in socketError.stackTraceToString())
            assertFalse("s3cret" in PairRequestDto("s3cret", "端末").toString())
        }

    @Test
    fun readsAnswersAndErrors() =
        runBlocking {
            body = """{"client_id":"c","token":"abc"}"""
            assertEquals(AccessToken("abc"), api().pair("robot.local", port, "s", "端末").getOrThrow())
            status = 403
            body = """{"code":"PAIRING_CLOSED","message":"closed"}"""
            assertEquals(RobotError.PAIRING_CLOSED, api().pair("robot.local", port, "s", "端末").robotError)
            status = 401
            body = "not json"
            assertEquals(RobotError.UNAUTHORIZED, api().unpair("robot.local", port, AccessToken("t")).robotError)
        }

    @Test
    fun neverSendsOutsideTheHome() =
        runBlocking {
            for (addresses in listOf(listOf("203.0.113.9"), listOf("127.0.0.1"), listOf("192.168.0.1", "8.8.8.8"))) {
                val api = api(development = false, addresses = addresses)
                assertEquals(RobotError.ADDRESS_NOT_ALLOWED, api.info("robot.local", port).robotError)
            }
            assertEquals(RobotError.ADDRESS_NOT_ALLOWED, api().info("8.8.8.8", port).robotError)
            assertEquals(RobotError.NOT_CONNECTED, api(addresses = emptyList()).info("robot.local", port).robotError)
            assertTrue(received.isEmpty())
        }

    @Test
    fun resolvesNamesToIpv4() =
        runBlocking {
            assertEquals(listOf("127.0.0.1"), SystemHostResolver().resolve("localhost"))
            assertEquals(emptyList(), SystemHostResolver().resolve("no-such-host.invalid"))
        }
}

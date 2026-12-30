package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.pairing.HomeAddress
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotConstants.Video
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.VideoFrame
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeVideoSocket : VideoSocket {
    private val incoming = Channel<ByteArray>(Channel.UNLIMITED)
    private var code: Int? = null
    var closedWith: Int? = null
    var pings = 0

    fun give(bytes: ByteArray) {
        incoming.trySend(bytes)
    }

    fun closeByRobot(code: Int?) {
        this.code = code
        incoming.close()
    }

    override suspend fun receive(): ByteArray? = incoming.receiveCatching().getOrNull()

    override suspend fun send(text: String) {
        pings++
    }

    override suspend fun closeCode(): Int? = code

    override suspend fun close(code: Int) {
        closedWith = code
        incoming.close()
    }
}

private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

/** 大きさだけが書いてある JPEG の頭。 */
private fun jpeg(
    width: Int = 640,
    height: Int = 480,
) = bytes(0xFF, 0xD8, 0xFF, 0xE0, 0, 4, 1, 2) +
    bytes(0xFF, 0xC0, 0, 11, 8, height shr 8, height and 0xFF, width shr 8, width and 0xFF, 1, 1, 0x11, 0)

private fun packed(
    sequence: Int,
    jpeg: ByteArray = jpeg(),
    version: Int = 1,
) = bytes(version, 0, 0, 0, 0, 0, 0, sequence, 0, 0, 0, 0, 0, 0, 0, 9) + jpeg

@OptIn(ExperimentalCoroutinesApi::class)
class VideoReceiverTest {
    private val controls = mutableListOf<FakeSocket>()
    private val videos = mutableListOf<Pair<Long, FakeVideoSocket>>()
    private val openedTo = mutableListOf<Pair<Endpoint, String>>()
    private val received = mutableListOf<VideoFrame>()
    private var reachable = true
    private var addresses = listOf("192.168.0.5")
    private val video get() = videos.last().second
    private val robot = PairedRobot("robot-1", "ロボット", "robot-base.local", 8080)

    private fun TestScope.gateway(token: Result<AccessToken> = Result.success(AccessToken("token"))) =
        WebSocketRobotGateway(
            sockets = { _, _ -> FakeSocket().also { controls += it } },
            videos = { endpoint, given ->
                openedTo += endpoint to given.value
                check(reachable) { "refused" }
                FakeVideoSocket().also { videos += currentTime to it }
            },
            endpoints = Endpoints({ addresses }, HomeAddress(allowDevelopment = false)),
            tokens = FakeTokens(token),
            scope = backgroundScope,
            nowMs = { currentTime },
        )

    private fun TestScope.watch(gateway: WebSocketRobotGateway): Job =
        backgroundScope.launch { gateway.video.collect { received += it } }.also { runCurrent() }

    /** 操作用の接続は、ずっと生きている。 */
    private suspend fun TestScope.connected(): WebSocketRobotGateway {
        val gateway = gateway()
        gateway.connect(robot)
        runCurrent()
        backgroundScope.launch {
            while (true) {
                controls.last().giveStatus()
                delay(200)
            }
        }
        runCurrent()
        return gateway
    }

    private fun TestScope.give(vararg frames: ByteArray) {
        for (frame in frames) {
            video.give(frame)
            runCurrent()
        }
    }

    private val sequences get() = received.map { it.sequence.toInt() }

    @Test
    fun opensOnlyWhileWatchedAndConnected() =
        runTest {
            val gateway = gateway()
            val watching = watch(gateway)
            gateway.connect(robot)
            runCurrent()
            assertTrue(videos.isEmpty(), "操作用の最初の status より前に開いた")
            controls.last().giveStatus()
            runCurrent()
            assertEquals(Endpoint("192.168.0.5", 8080) to "token", openedTo.single())
            give(packed(1), packed(2))
            assertEquals(listOf(1, 2), sequences)
            assertContentEquals(jpeg(), received.last().jpeg)

            // 遅延の値だけが変わっても、つなぎ直さない
            for (attempt in 1..5) {
                controls.last().giveStatus()
                advanceTimeBy(500)
                runCurrent()
            }
            assertEquals(1, videos.size)

            watching.cancel()
            runCurrent()
            assertEquals(1000, video.closedWith)
            advanceTimeBy(1000)
            assertEquals(1, videos.size)
        }

    @Test
    fun followsTheControlConnection() =
        runTest {
            val gateway = connected()
            watch(gateway)
            assertEquals(1, videos.size)
            controls.last().closeByRobot(null)
            runCurrent()
            assertEquals(1000, video.closedWith)
            advanceTimeBy(501)
            runCurrent()
            advanceTimeBy(300)
            runCurrent()
            assertEquals(2, videos.size)
            gateway.disconnect()
            runCurrent()
            assertEquals(1000, video.closedWith)
            advanceTimeBy(20_000)
            assertEquals(2, videos.size)
        }

    @Test
    fun onlyTheVideoIsReopenedWhenItBreaks() =
        runTest {
            val gateway = connected()
            watch(gateway)
            give(packed(7))
            reachable = false
            val start = currentTime
            video.closeByRobot(1001)
            runCurrent()
            val attempts = mutableListOf<Long>()
            while (attempts.size < 6) {
                val count = openedTo.size
                while (openedTo.size == count) advanceTimeBy(100).also { runCurrent() }
                attempts += currentTime - start
            }
            assertEquals(listOf<Long>(500, 1500, 3500, 7500, 12500, 17500), attempts)
            assertEquals(1, controls.size)
            assertIs<ConnectionState.Connected>(gateway.connection.value)

            reachable = true
            advanceTimeBy(5001)
            // 本体が起動し直した後は、小さい連番からでも受け取り直す
            give(packed(1))
            assertEquals(listOf(7, 1), sequences)
            video.closeByRobot(null)
            advanceTimeBy(501)
            runCurrent()
            assertEquals(3, videos.size)
        }

    @Test
    fun aSilentVideoIsReopenedButAStalledPictureIsNot() =
        runTest {
            val gateway = connected()
            watch(gateway)
            // 画像が来なくても、pong が届いていれば接続は生きている
            for (second in 1..5) {
                video.give(ByteArray(0))
                advanceTimeBy(1000)
                runCurrent()
            }
            assertEquals(1, videos.size)
            assertTrue(video.pings >= 5)
            // 最後の pong は1秒前。そこから3秒で切り、0.5秒後につなぎ直す
            advanceTimeBy(2001)
            runCurrent()
            assertEquals(1000, video.closedWith)
            assertEquals(1, videos.size)
            advanceTimeBy(500)
            runCurrent()
            assertEquals(2, videos.size)
            assertEquals(1, controls.size)
        }

    @Test
    fun givesUpWhenTryingAgainWouldNotHelp() {
        for ((code, tries) in listOf(4401 to 1, 4409 to 1, 4429 to 2, 1011 to 2)) {
            runTest {
                videos.clear()
                val gateway = connected()
                val watching = watch(gateway)
                video.closeByRobot(code)
                runCurrent()
                advanceTimeBy(600)
                runCurrent()
                assertEquals(tries, videos.size, "$code")
                assertIs<ConnectionState.Connected>(gateway.connection.value)
                watching.cancel()
            }
        }
    }

    @Test
    fun theTokenStaysAtHome() =
        runTest {
            val gateway = connected()
            addresses = listOf("8.8.8.8")
            watch(gateway)
            advanceTimeBy(10_000)
            assertTrue(openedTo.isEmpty())

            val unreadable = gateway(robotFailure(RobotError.SECRET_UNREADABLE))
            unreadable.connect(robot)
            watch(unreadable)
            assertTrue(openedTo.isEmpty())
        }

    @Test
    fun oldRepeatedAndBrokenFramesAreDropped() =
        runTest {
            watch(connected())
            give(packed(5), packed(5), packed(4))
            assertEquals(listOf(5), sequences)
            give(
                packed(6, version = 2),
                packed(6, jpeg(width = Video.MAX_WIDTH_PX + 1)),
                packed(6, jpeg(height = Video.MAX_HEIGHT_PX + 1)),
                packed(6, jpeg(width = 0)),
                packed(6, bytes(0xFF, 0xD8, 0xFF, 0xDA)),
                packed(6, jpeg() + ByteArray(Video.MAX_FRAME_BYTES)),
                packed(6, jpeg(Video.MAX_WIDTH_PX, Video.MAX_HEIGHT_PX)),
            )
            assertEquals(listOf(5, 6), sequences)
            assertEquals(1, videos.size)
        }

    @Test
    fun aSlowScreenGetsOnlyTheLatest() =
        runTest {
            val gateway = connected()
            backgroundScope.launch {
                gateway.video.collect {
                    received += it
                    delay(1000)
                }
            }
            runCurrent()
            give(*Array(10) { packed(it + 1) })
            advanceTimeBy(1001)
            runCurrent()
            assertEquals(listOf(1, 10), sequences)
        }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun readsTheSharedVectors() {
        val vectors = Json.parseToJsonElement(ProtocolVectors.all.getValue("video/frame")).jsonObject

        fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content
        for (case in vectors.getValue("valid").jsonArray.map { it.jsonObject }) {
            val frame = assertNotNull(decodeVideoFrame(case.text("hex").hexToByteArray()), case.text("name"))
            assertEquals(case.getValue("seq").jsonPrimitive.long, frame.sequence)
            assertEquals(case.getValue("captured_at_ms").jsonPrimitive.long, frame.capturedAtMs)
            assertEquals(case.text("jpeg_hex"), frame.jpeg.toHexString())
        }
        for (case in vectors.getValue("invalid").jsonArray.map { it.jsonObject }) {
            assertNull(decodeVideoFrame(case.text("hex").hexToByteArray()), case.text("name"))
        }
    }

    @Test
    fun theSizeIsReadWithoutDecoding() {
        assertEquals(ImageSize(640, 480), jpegSize(jpeg()))
        val head = bytes(0xFF, 0xD8)
        val frame = jpeg().copyOfRange(8, jpeg().size)
        assertEquals(ImageSize(640, 480), jpegSize(head + bytes(0xFF, 0xFF, 0xC4, 0, 2) + frame))
        assertEquals(ImageSize(640, 480), jpegSize(head + bytes(0xFF, 0x01, 0xFF, 0xD0) + frame))
        // どこで切れていても、落ちずに断る
        for (end in 0..16) assertNull(jpegSize(jpeg().copyOf(end)), "$end")
        assertNull(jpegSize(head + bytes(0xFF, 0xE0, 0, 0) + frame))
        assertNull(jpegSize(head + bytes(0, 0) + frame))
    }
}

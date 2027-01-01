package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.drive.DriveCommand
import com.io.iot.robot.base.domain.drive.HeadCommand
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.robot.ConnectionError
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotConstants.Protocol
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotEvent
import com.io.iot.robot.base.domain.robot.RobotGateway
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.RobotStatus
import com.io.iot.robot.base.domain.robot.VideoFrame
import com.io.iot.robot.base.domain.robot.robotError
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive

private const val NORMAL_CLOSURE = 1000

/**
 * 操作用の WebSocket で本体とつながる。切れたら、間隔を空けてつなぎ直す。
 *
 * 中の状態に鍵をかけていないので、scope も、呼び出しも、同じ1つのスレッドで動かす。
 */
class WebSocketRobotGateway(
    private val sockets: ControlSocketFactory,
    videos: VideoSocketFactory,
    private val endpoints: Endpoints,
    private val tokens: TokenStore,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
) : RobotGateway {
    private val receiver = VideoReceiver(videos, endpoints, tokens, nowMs)
    private val target = MutableStateFlow<PairedRobot?>(null)

    private val _connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connection: StateFlow<ConnectionState> = _connection.asStateFlow()

    /** つなぎ直している間は、最後の値を残す。操作してよいかは connection で決める。 */
    private val _status = MutableStateFlow<RobotStatus?>(null)
    override val status: StateFlow<RobotStatus?> = _status.asStateFlow()

    private val _events =
        MutableSharedFlow<RobotEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val events: Flow<RobotEvent> = _events.asSharedFlow()

    /** 操作用の接続ができている間だけつなぐ。操作用が切れたら、映像も閉じる。 */
    @OptIn(ExperimentalCoroutinesApi::class)
    override val video: Flow<VideoFrame> =
        combine(target, _connection) { robot, connection -> robot.takeIf { connection is ConnectionState.Connected } }
            // 遅延の値が変わっただけでは、つなぎ直さない
            .distinctUntilChanged()
            .flatMapLatest { robot -> if (robot == null) emptyFlow() else receiver.frames(robot) }
            // 画面が遅れたら、最新の1枚だけを残す。内側に付けると、flatMapLatest の中に古い画像が溜まる
            .conflate()

    private var loop: Job? = null
    private var session: Session? = null

    override suspend fun connect(robot: PairedRobot) {
        disconnect()
        target.value = robot
        _connection.value = ConnectionState.Connecting
        loop = scope.launch { stayConnected(robot) }
    }

    override suspend fun disconnect() {
        withContext(NonCancellable) {
            // 1000 で閉じると、本体は操縦の正常な終了として扱う
            session?.socket?.close(NORMAL_CLOSURE)
            loop?.cancelAndJoin()
        }
        loop = null
        _connection.value = ConnectionState.Disconnected
        _status.value = null
    }

    override fun drive(command: DriveCommand) {
        session?.drive(command)
    }

    override fun head(command: HeadCommand) {
        session?.head(command)
    }

    override suspend fun request(request: RobotRequest): Result<Unit> {
        val current = session
        // 緊急停止だけは、最初の status を待たずに送る
        if (current == null || !(current.ready || request is RobotRequest.EmergencyStop)) {
            return robotFailure(RobotError.NOT_CONNECTED)
        }
        return current.request(request)
    }

    private suspend fun stayConnected(robot: PairedRobot) {
        var attempt = 0
        var poweredOff = false
        while (true) {
            when (val ending = runOnce(robot)) {
                is Ending.GiveUp -> {
                    _connection.value = ConnectionState.Failed(ending.cause)
                    return
                }

                is Ending.Retry -> {
                    if (ending.wasReady) attempt = 0
                    // 電源が切れた後は何度試してもつながらない。次につながるまで、理由を覚えておく
                    poweredOff = ending.poweringOff || (poweredOff && !ending.wasReady)
                }
            }
            attempt++
            _connection.value = ConnectionState.Reconnecting(attempt, poweredOff)
            delay(RETRY_MS[minOf(attempt, RETRY_MS.size) - 1])
        }
    }

    private suspend fun runOnce(robot: PairedRobot): Ending {
        val token = tokens.load(robot.robotId).getOrElse { return endingOf(Result.failure<Unit>(it).robotError) }
        // 機体の IP アドレスは変わりうるので、つなぐたびに名前から調べる
        val endpoint =
            endpoints.find(robot.host, robot.port).getOrElse { return endingOf(Result.failure<Unit>(it).robotError) }
        val socket =
            try {
                withTimeoutOrNull(OPEN_TIMEOUT_MS) { sockets.open(endpoint, token) }
            } catch (_: Exception) {
                // 通信の部品が中で取り消された場合もここに来る。自分が取り消されたときだけ終わる
                currentCoroutineContext().ensureActive()
                null
            } ?: return Ending.Retry(wasReady = false)
        val opened = Session(socket)
        session = opened
        try {
            return opened.run()
        } finally {
            session = null
            opened.failPending()
        }
    }

    private fun endingOf(error: RobotError?): Ending =
        when (error) {
            RobotError.UNAUTHORIZED -> Ending.GiveUp(ConnectionError.UNAUTHORIZED)
            RobotError.SECRET_UNREADABLE -> Ending.GiveUp(ConnectionError.SECRET_UNREADABLE)
            RobotError.ADDRESS_NOT_ALLOWED -> Ending.GiveUp(ConnectionError.ADDRESS_NOT_ALLOWED)
            RobotError.NOT_SUPPORTED -> Ending.GiveUp(ConnectionError.NOT_SUPPORTED)
            else -> Ending.Retry(wasReady = false)
        }

    private sealed interface Ending {
        data class Retry(
            val wasReady: Boolean,
            val poweringOff: Boolean = false,
        ) : Ending

        data class GiveUp(
            val cause: ConnectionError,
        ) : Ending
    }

    /** 1回の接続。送信待ちを次の接続へ持ち越さないよう、つなぐたびに作り直す。 */
    private inner class Session(
        val socket: ControlSocket,
    ) {
        var ready = false
            private set
        private val urgent = Channel<ClientMessage>(Channel.UNLIMITED)
        private val drives = Channel<DriveCommand>(Channel.CONFLATED)
        private val heads = Channel<HeadCommand>(Channel.CONFLATED)
        private val waiting = mutableMapOf<String, CompletableDeferred<Result<Unit>>>()
        private var poweringOff = false
        private val roundTripsMs = ArrayDeque<Int>()
        private var receivedAtMs = nowMs()

        fun drive(command: DriveCommand) {
            // 届いていない間に送ると、OS の送信待ちに溜まり、回復したときに古い指令がまとめて届く
            val flowing = nowMs() - receivedAtMs <= STALLED_AFTER_MS
            if (ready && (flowing || command == DriveCommand.ZERO)) {
                drives.trySend(command)
            }
        }

        fun head(command: HeadCommand) {
            if (ready && nowMs() - receivedAtMs <= STALLED_AFTER_MS) {
                heads.trySend(command)
            }
        }

        suspend fun request(request: RobotRequest): Result<Unit> {
            val answer = CompletableDeferred<Result<Unit>>()
            waiting[request.requestId] = answer
            try {
                urgent.trySend(request.toDto())
                return withTimeoutOrNull(REQUEST_TIMEOUT_MS) { answer.await() } ?: robotFailure(RobotError.NO_RESPONSE)
            } finally {
                if (waiting[request.requestId] === answer) {
                    waiting -= request.requestId
                }
            }
        }

        fun failPending() {
            waiting.values.toList().forEach { it.complete(robotFailure(RobotError.NOT_CONNECTED)) }
        }

        suspend fun run(): Ending =
            coroutineScope {
                launch { sendAll() }
                launch { pingAll() }
                val timedOut = !receiveAll()
                coroutineContext.cancelChildren()
                if (timedOut) {
                    // 1000 で閉じると、通信断が「操縦の終了」と伝わる
                    socket.close(Protocol.WS_CLOSE_IDLE)
                    Ending.Retry(ready, poweringOff)
                } else {
                    when (socket.closeCode()) {
                        Protocol.WS_CLOSE_UNAUTHORIZED -> Ending.GiveUp(ConnectionError.UNAUTHORIZED)
                        Protocol.WS_CLOSE_VERSION_MISMATCH -> Ending.GiveUp(ConnectionError.PROTOCOL_MISMATCH)
                        Protocol.WS_CLOSE_TOO_MANY_CLIENTS -> Ending.GiveUp(ConnectionError.TOO_MANY_CLIENTS)
                        else -> Ending.Retry(ready, poweringOff)
                    }
                }
            }

        /** 閉じられたら true、一定の時間なにも届かなければ false。 */
        private suspend fun receiveAll(): Boolean {
            while (true) {
                // null は「閉じた」なので、時間切れの null と区別するために包む
                val received =
                    withTimeoutOrNull(Protocol.APP_DISCONNECT_AFTER_MS.toLong()) { listOf(socket.receive()) }
                        ?: return false
                receive(received.single() ?: return true)
            }
        }

        private fun receive(text: String) {
            receivedAtMs = nowMs()
            when (val message = decodeRobotMessage(text)) {
                is StatusDto -> {
                    _status.value = message.toDomain()
                    if (!ready) {
                        ready = true
                        showConnected()
                    }
                }

                is EventDto -> {
                    if (message.kind == POWER_SHUTDOWN) {
                        poweringOff = true
                        if (ready) showConnected()
                    }
                    _events.tryEmit(message.toDomain())
                }

                is AckDto -> {
                    message.requestId?.let { waiting[it] }?.complete(message.toResult())
                }

                is PongDto -> {
                    measure(message)
                }

                null -> {}
            }
        }

        private fun measure(pong: PongDto) {
            val sentAtMs = pong.t.content.toLongOrNull() ?: return
            roundTripsMs.addLast((nowMs() - sentAtMs).coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
            if (roundTripsMs.size > ROUND_TRIPS) {
                roundTripsMs.removeFirst()
            }
            if (ready) {
                showConnected()
            }
        }

        private fun showConnected() {
            val roundTripMs = roundTripsMs.sorted().getOrNull(roundTripsMs.size / 2)
            _connection.value = ConnectionState.Connected(roundTripMs, poweringOff)
        }

        private suspend fun sendAll() {
            var driveSeq = 0L
            var headSeq = 0L
            try {
                while (true) {
                    // 上に書いた順に選ばれる。要求、とくに緊急停止を、走行の指令より先に送る
                    val message: ClientMessage =
                        select {
                            urgent.onReceive { it }
                            drives.onReceive { it.toDto(++driveSeq) }
                            heads.onReceive { it.toDto(++headSeq) }
                        }
                    socket.send(encodeClientMessage(message))
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                // 送れないときは、受信の側が切断として扱う
            }
        }

        private suspend fun pingAll() {
            while (true) {
                urgent.trySend(PingDto(Protocol.VERSION, JsonPrimitive(nowMs())))
                delay(Protocol.PING_INTERVAL_MS.toLong())
            }
        }
    }

    private companion object {
        val RETRY_MS = longArrayOf(500, 1000, 2000, 4000, 5000)
        const val OPEN_TIMEOUT_MS = 5000L
        const val REQUEST_TIMEOUT_MS = 3000L
        const val ROUND_TRIPS = 5
        const val POWER_SHUTDOWN = "power.shutdown"

        /** 5 Hz の status が、続けて3件届かない時間。 */
        const val STALLED_AFTER_MS = 600L
    }
}

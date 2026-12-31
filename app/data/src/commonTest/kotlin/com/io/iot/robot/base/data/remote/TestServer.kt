package com.io.iot.robot.base.data.remote

import io.ktor.http.websocket.websocketServerAccept
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.network.sockets.port
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readByte
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readUTF8Line
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.experimental.xor

/** 閉じない。使っている間に閉じると、iOS では試験のプロセスごと落ちる。 */
private val selector by lazy { SelectorManager(Dispatchers.Default) }

/**
 * 届いた文字と、返す文字を、そのまま扱うサーバー。
 *
 * 途中で切れる応答や、異常な切断も作る。どの OS の通信の部品にも、同じ相手をさせる。
 */
internal class TestServer(
    address: String = "127.0.0.1",
    private val serve: suspend Exchange.() -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server: ServerSocket = runBlocking { aSocket(selector).tcp().bind(address, 0) }
    val port = (server.localAddress as InetSocketAddress).port

    init {
        scope.launch {
            while (true) {
                val socket = server.accept()
                launch { answer(socket) }
            }
        }
    }

    private suspend fun answer(socket: Socket) {
        try {
            val input = socket.openReadChannel()
            val head = generateSequenceSuspending { input.readUTF8Line()?.takeIf(String::isNotEmpty) }
            if (head.isEmpty()) {
                return
            }
            val exchange = Exchange(head, input, socket.openWriteChannel())
            exchange.readBody()
            exchange.serve()
            exchange.output.flush()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // 相手が先に閉じた。何が届いたかは、試験の側で確かめる
        } finally {
            socket.close()
        }
    }

    /** 終わるまで待つ。途中で次のサーバーを始めると、同じ番号のソケットを取り違えて閉じうる。 */
    fun close() =
        runBlocking {
            // 先に閉じると、待ち受けの処理が例外で終わる
            scope.coroutineContext.job.cancelAndJoin()
            server.close()
        }

    private suspend fun <T : Any> generateSequenceSuspending(next: suspend () -> T?): List<T> =
        buildList { while (true) add(next() ?: break) }
}

internal class Exchange(
    val head: List<String>,
    private val input: ByteReadChannel,
    val output: ByteWriteChannel,
) {
    val requestLine = head.first().removeSuffix(" HTTP/1.1")
    var body = ""
        private set

    fun header(name: String): String? =
        head.firstOrNull { it.startsWith("$name:", ignoreCase = true) }?.substringAfter(':')?.trim()

    suspend fun readBody() {
        header("Content-Length")?.toInt()?.let { body = input.readByteArray(it).decodeToString() }
    }

    suspend fun write(text: String) {
        output.writeFully(text.encodeToByteArray())
        output.flush()
    }

    /** WebSocket としてつながった形にする。 */
    suspend fun upgrade() {
        val accept = websocketServerAccept(checkNotNull(header("Sec-WebSocket-Key")))
        write(
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\n\r\n",
        )
    }

    suspend fun sendText(text: String) = sendFrame(TEXT, text.encodeToByteArray())

    suspend fun sendBinary(payload: ByteArray) {
        sendLongHeader(payload.size.toLong())
        output.writeFully(payload)
        output.flush()
    }

    /** 長さを8バイトで書いた見出しだけを送る。 */
    suspend fun sendLongHeader(length: Long) {
        val bytes = ByteArray(Long.SIZE_BYTES) { (length shr (Long.SIZE_BITS - Byte.SIZE_BITS * (it + 1))).toByte() }
        output.writeFully(byteArrayOf((FINAL or BINARY).toByte(), LENGTH_MASK.toByte()) + bytes)
        output.flush()
    }

    suspend fun sendClose(code: Int) = sendFrame(CLOSE, byteArrayOf((code shr 8).toByte(), code.toByte()))

    private suspend fun sendFrame(
        kind: Int,
        payload: ByteArray,
    ) {
        check(payload.size < LONG_LENGTH)
        output.writeFully(byteArrayOf((FINAL or kind).toByte(), payload.size.toByte()) + payload)
        output.flush()
    }

    /** 相手から閉じる合図が届くまで読み、そのコードを返す。 */
    suspend fun awaitClose(): Int {
        while (true) {
            val kind = input.readByte().toInt() and KIND_MASK
            val length = input.readByte().toInt() and LENGTH_MASK
            check(length < LONG_LENGTH)
            val mask = input.readByteArray(MASK_BYTES)
            val payload = input.readByteArray(length)
            if (kind == CLOSE) {
                val code = ByteArray(2) { payload[it] xor mask[it] }
                return (code[0].toInt() and BYTE shl 8) or (code[1].toInt() and BYTE)
            }
        }
    }

    private companion object {
        const val TEXT = 1
        const val BINARY = 2
        const val CLOSE = 8
        const val FINAL = 0x80
        const val KIND_MASK = 0x0f
        const val LENGTH_MASK = 0x7f
        const val LONG_LENGTH = 126
        const val MASK_BYTES = 4
        const val BYTE = 0xff
    }
}

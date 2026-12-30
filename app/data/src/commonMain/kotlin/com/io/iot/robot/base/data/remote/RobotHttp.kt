package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException

/** 本体の HTTP。接続先の判定と、秘密の値を漏らさない扱いを、すべての要求でそろえる。 */
class RobotHttp(
    private val client: HttpClient,
    private val endpoints: Endpoints,
) {
    internal suspend fun <T> call(
        host: String,
        port: Int,
        method: HttpMethod,
        path: String,
        token: AccessToken? = null,
        body: String? = null,
        timeoutMs: Long = TIMEOUT_MS,
        read: (String) -> T,
    ): Result<T> {
        val send: suspend (Endpoint) -> Result<T> = { endpoint ->
            val response =
                client.request(endpoint.url(path)) {
                    this.method = method
                    authorize(token)
                    body?.let { setBody(TextContent(it, ContentType.Application.Json)) }
                }
            val text = response.bodyAsText()
            if (response.status.isSuccess()) {
                Result.success(read(text))
            } else {
                robotFailure(errorOf(text, response.status))
            }
        }
        return guarded(host, port, timeoutMs, send)
    }

    /**
     * 中身を、maxBytes まで読む。
     *
     * 超えるものは、読み切る前に断る。途中で切れたものを、成功として返さない。
     */
    internal suspend fun download(
        host: String,
        port: Int,
        path: String,
        token: AccessToken,
        maxBytes: Int,
    ): Result<ByteArray> =
        guarded(host, port, DOWNLOAD_TIMEOUT_MS) { endpoint ->
            client.prepareGet(endpoint.url(path)) { authorize(token) }.execute { response ->
                val length = response.contentLength()
                when {
                    !response.status.isSuccess() -> {
                        val text =
                            response
                                .bodyAsChannel()
                                .readUpTo(MAX_ERROR_BYTES)
                                ?.decodeToString()
                                .orEmpty()
                        robotFailure(errorOf(text, response.status))
                    }

                    length != null && length > maxBytes -> {
                        robotFailure(RobotError.INVALID_REQUEST)
                    }

                    else -> {
                        val bytes = response.bodyAsChannel().readUpTo(maxBytes)
                        when {
                            bytes == null -> robotFailure(RobotError.INVALID_REQUEST)
                            length != null && bytes.size.toLong() != length -> robotFailure(RobotError.NOT_CONNECTED)
                            else -> Result.success(bytes)
                        }
                    }
                }
            }
        }

    /** 上限を超えたら null。 */
    private suspend fun ByteReadChannel.readUpTo(maxBytes: Int): ByteArray? {
        val bytes = readRemaining(maxBytes + 1L).readByteArray()
        return bytes.takeIf { it.size <= maxBytes }
    }

    private fun Endpoint.url(path: String) = "http://$address:$port$path"

    private fun HttpRequestBuilder.authorize(token: AccessToken?) {
        token?.let { header(HttpHeaders.Authorization, "Bearer ${it.value}") }
    }

    private suspend fun <T> guarded(
        host: String,
        port: Int,
        timeoutMs: Long,
        send: suspend (Endpoint) -> Result<T>,
    ): Result<T> {
        val endpoint = endpoints.find(host, port).getOrElse { return Result.failure(it) }
        return try {
            withTimeoutOrNull(timeoutMs) { send(endpoint) } ?: robotFailure(RobotError.NOT_CONNECTED)
        } catch (error: CancellationException) {
            throw error
        } catch (_: SerializationException) {
            robotFailure(RobotError.UNKNOWN)
        } catch (_: Exception) {
            // 例外の文には、送った内容が入りうるので渡さない
            robotFailure(RobotError.NOT_CONNECTED)
        }
    }

    private fun errorOf(
        text: String,
        status: HttpStatusCode,
    ): RobotError =
        try {
            protocolJson.decodeFromString<ErrorDto>(text).toRobotError()
        } catch (_: SerializationException) {
            if (status == HttpStatusCode.Unauthorized) RobotError.UNAUTHORIZED else RobotError.UNKNOWN
        }

    private companion object {
        const val TIMEOUT_MS = 5000L

        /** 遅い Wi-Fi でも、1枚を読み切れる長さにする。 */
        const val DOWNLOAD_TIMEOUT_MS = 30_000L
        const val MAX_ERROR_BYTES = 65_536
    }
}

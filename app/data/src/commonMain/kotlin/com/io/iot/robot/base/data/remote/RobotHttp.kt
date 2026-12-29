package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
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
        val endpoint = endpoints.find(host, port).getOrElse { return Result.failure(it) }
        return try {
            withTimeoutOrNull(timeoutMs) {
                val response =
                    client.request("http://${endpoint.address}:${endpoint.port}$path") {
                        this.method = method
                        token?.let { header(HttpHeaders.Authorization, "Bearer ${it.value}") }
                        body?.let { setBody(TextContent(it, ContentType.Application.Json)) }
                    }
                val text = response.bodyAsText()
                if (response.status.isSuccess()) {
                    Result.success(read(text))
                } else {
                    robotFailure(errorOf(text, response.status))
                }
            } ?: robotFailure(RobotError.NOT_CONNECTED)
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
    }
}

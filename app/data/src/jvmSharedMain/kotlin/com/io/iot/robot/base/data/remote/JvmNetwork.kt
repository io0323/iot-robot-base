package com.io.iot.robot.base.data.remote

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

actual fun createRobotHttpClient(): HttpClient =
    HttpClient(OkHttp) {
        configureForRobot()
        engine {
            config {
                followRedirects(false)
                followSslRedirects(false)
                // 端末に設定された代理のサーバーへ、トークンを渡さない
                proxy(Proxy.NO_PROXY)
                connectTimeout(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
            }
        }
    }

private const val CONNECT_TIMEOUT_S = 5L

/** OS の名前の解決を使う。本体は IPv4 で待ち受けるので、IPv6 は使わない。 */
class SystemHostResolver : HostResolver {
    override suspend fun resolve(host: String): List<String> =
        withContext(Dispatchers.IO) {
            try {
                InetAddress.getAllByName(host).filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
            } catch (_: UnknownHostException) {
                emptyList()
            }
        }
}

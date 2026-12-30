package com.io.iot.robot.base.data.remote

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.darwin.KtorNSURLSessionDelegate
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.Foundation.NSHTTPCookieAcceptPolicy
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.darwin.inet_ntop
import platform.posix.AF_INET
import platform.posix.CLOCK_MONOTONIC_RAW
import platform.posix.INET_ADDRSTRLEN
import platform.posix.SOCK_STREAM
import platform.posix.addrinfo
import platform.posix.clock_gettime_nsec_np
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.sockaddr_in

private const val CONNECT_TIMEOUT_S = 5.0
private const val NANOS_PER_MS = 1_000_000UL

actual fun createRobotHttpClient(): HttpClient {
    val delegate = KtorNSURLSessionDelegate()
    // Ktor に作らせると、画面のスレッドで作ったときに、通知が並行に届くキューを使う。null なら順番に届く
    val session = NSURLSession.sessionWithConfiguration(robotSessionConfiguration(), delegate, delegateQueue = null)
    return HttpClient(Darwin) {
        configureForRobot()
        engine { usePreconfiguredSession(session, delegate) }
    }
}

/** 写真とトークンを、端末のファイルにも、ほかの相手にも渡さない設定。 */
internal fun robotSessionConfiguration(): NSURLSessionConfiguration =
    NSURLSessionConfiguration.ephemeralSessionConfiguration().apply {
        URLCache = null
        requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData
        HTTPCookieStorage = null
        HTTPShouldSetCookies = false
        HTTPCookieAcceptPolicy = NSHTTPCookieAcceptPolicy.NSHTTPCookieAcceptPolicyNever
        URLCredentialStorage = null
        // 端末に設定された代理のサーバーへ、トークンを渡さない。null にすると、端末の設定を使う
        connectionProxyDictionary = PROXY_KEYS.associateWith { 0 }
        timeoutIntervalForRequest = CONNECT_TIMEOUT_S
    }

private val PROXY_KEYS =
    listOf("HTTPEnable", "HTTPSEnable", "SOCKSEnable", "ProxyAutoConfigEnable", "ProxyAutoDiscoveryEnable")

/** OS の名前の解決を使う。本体は IPv4 で待ち受けるので、IPv6 は使わない。 */
@OptIn(ExperimentalForeignApi::class)
class SystemHostResolver(
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : HostResolver {
    override suspend fun resolve(host: String): List<String> =
        withContext(dispatcher) {
            memScoped {
                val hints = alloc<addrinfo>()
                hints.ai_family = AF_INET
                hints.ai_socktype = SOCK_STREAM
                val found = allocPointerTo<addrinfo>()
                if (getaddrinfo(host, null, hints.ptr, found.ptr) != 0) {
                    return@memScoped emptyList()
                }
                try {
                    generateSequence(found.value) { it.pointed.ai_next }
                        .mapNotNull { entry ->
                            val address =
                                entry.pointed.ai_addr
                                    ?.reinterpret<sockaddr_in>()
                                    ?.pointed ?: return@mapNotNull null
                            val text = allocArray<ByteVar>(INET_ADDRSTRLEN)
                            inet_ntop(AF_INET, address.sin_addr.ptr, text, INET_ADDRSTRLEN.convert())?.toKString()
                        }.toList()
                } finally {
                    freeaddrinfo(found.value)
                }
            }
        }
}

/** 端末のスリープ中も進み、時計合わせで戻らない時刻。 */
@OptIn(ExperimentalForeignApi::class)
fun continuousTimeMs(): Long = (clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW.convert()) / NANOS_PER_MS).toLong()

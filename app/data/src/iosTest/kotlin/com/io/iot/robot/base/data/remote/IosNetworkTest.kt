package com.io.iot.robot.base.data.remote

import com.io.iot.robot.base.domain.pairing.AccessToken
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSHTTPCookieAcceptPolicy
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.dataTaskWithURL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IosNetworkTest {
    /** P5a-07、P5a-09。 */
    @Test
    fun leavesNothingOnTheDeviceAndUsesNoProxy() {
        val configuration = robotSessionConfiguration()
        assertNull(configuration.URLCache)
        assertNull(configuration.HTTPCookieStorage)
        assertNull(configuration.URLCredentialStorage)
        assertEquals(NSHTTPCookieAcceptPolicy.NSHTTPCookieAcceptPolicyNever, configuration.HTTPCookieAcceptPolicy)
        // null だと、端末の設定を使う
        val proxies = configuration.connectionProxyDictionary!!
        assertTrue(proxies.isNotEmpty() && proxies.values.all { (it as Number).toInt() == 0 })
    }

    /**
     * CI で、応答のない代理のサーバーを端末に設定して動かす。ほかの試験が通っても、設定が効いていなければ意味がない。
     *
     * 127.0.0.1 へは、どの設定でも代理を通らない。環境変数で受け取る、家庭内と同じ形のアドレスで比べる。
     */
    @Test
    fun theDeadProxyReallyBlocksOrdinaryConnections() =
        runBlocking {
            val address =
                NSProcessInfo.processInfo.environment["ROBOT_BASE_DEAD_PROXY"] as String? ?: return@runBlocking
            val server =
                TestServer(address) {
                    if (header("Upgrade") == null) {
                        write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
                    } else {
                        upgrade()
                        sendText("reached")
                        awaitClose()
                    }
                }
            val url = NSURL(string = "http://$address:${server.port}/")
            assertFalse(reaches(NSURLSessionConfiguration.defaultSessionConfiguration, url))
            assertTrue(reaches(robotSessionConfiguration(), url))
            val socket = DarwinControlSocketFactory().open(Endpoint(address, server.port), AccessToken("t0ken"))
            assertEquals("reached", socket.receive())
            socket.close(1000)
            server.close()
        }

    private suspend fun reaches(
        configuration: NSURLSessionConfiguration,
        url: NSURL,
    ): Boolean {
        val reached = CompletableDeferred<Boolean>()
        val session = NSURLSession.sessionWithConfiguration(configuration)
        session.dataTaskWithURL(url) { _, response, _ -> reached.complete(response != null) }.resume()
        return reached.await().also { session.invalidateAndCancel() }
    }

    /** スリープを除いた時刻より、小さくならない。 */
    @Test
    fun theClockIncludesSleep() {
        val awakeMs = (NSProcessInfo.processInfo.systemUptime * 1000).toLong()
        val first = continuousTimeMs()
        assertTrue(first >= awakeMs - 10, "$first < $awakeMs")
        assertTrue(continuousTimeMs() >= first)
    }
}

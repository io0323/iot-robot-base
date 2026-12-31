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
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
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
        // null だと、端末の設定を使う。本当に通らないことは、下の試験で確かめる
        assertEquals(emptyMap<Any?, Any?>(), configuration.connectionProxyDictionary)
    }

    /**
     * P5a-07。CI で、受け取ったものを覚える代理のサーバー（tools/recording_proxy.py）を端末に設定して動かす。
     *
     * 設定が効いていなければ意味がないので、普通の設定なら代理へ届くことも確かめる。
     * 直接つなげない相手を使う。つなげないときに、代理へ回す部品があるため。
     */
    @Test
    fun givesNothingToTheProxyOfTheDevice() =
        runBlocking {
            val proxy = NSProcessInfo.processInfo.environment["ROBOT_BASE_PROXY"] as String? ?: return@runBlocking
            load(NSURLSessionConfiguration.defaultSessionConfiguration, "http://$UNREACHABLE:8080/ordinary")
            load(robotSessionConfiguration(), "http://$UNREACHABLE:8080/ours")
            assertFails {
                DarwinControlSocketFactory().open(Endpoint(UNREACHABLE, 8080), AccessToken("t0ken"))
            }
            val seen = checkNotNull(load(NSURLSessionConfiguration.ephemeralSessionConfiguration, "http://$proxy/seen"))
            assertContains(seen, "/ordinary")
            assertFalse("/ours" in seen)
            assertFalse("t0ken" in seen || "/v1/control" in seen)
        }

    private suspend fun load(
        configuration: NSURLSessionConfiguration,
        url: String,
    ): String? {
        val loaded = CompletableDeferred<String?>()
        val session = NSURLSession.sessionWithConfiguration(configuration)
        session
            .dataTaskWithURL(NSURL(string = url)) { data, _, _ ->
                loaded.complete(data?.toByteArray()?.decodeToString())
            }.resume()
        return loaded.await().also { session.invalidateAndCancel() }
    }

    /** スリープを除いた時刻より、小さくならない。 */
    @Test
    fun theClockIncludesSleep() {
        val awakeMs = (NSProcessInfo.processInfo.systemUptime * 1000).toLong()
        val first = continuousTimeMs()
        assertTrue(first >= awakeMs - 10, "$first < $awakeMs")
        assertTrue(continuousTimeMs() >= first)
    }

    private companion object {
        /** 家庭内と同じ形で、どこにもない相手。 */
        const val UNREACHABLE = "10.77.0.1"
    }
}

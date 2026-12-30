package com.io.iot.robot.base.data.remote

import platform.Foundation.NSHTTPCookieAcceptPolicy
import platform.Foundation.NSProcessInfo
import kotlin.test.Test
import kotlin.test.assertEquals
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

    /** スリープを除いた時刻より、小さくならない。 */
    @Test
    fun theClockIncludesSleep() {
        val awakeMs = (NSProcessInfo.processInfo.systemUptime * 1000).toLong()
        val first = continuousTimeMs()
        assertTrue(first >= awakeMs - 10, "$first < $awakeMs")
        assertTrue(continuousTimeMs() >= first)
    }
}

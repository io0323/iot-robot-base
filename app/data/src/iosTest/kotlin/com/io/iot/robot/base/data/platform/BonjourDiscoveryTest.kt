package com.io.iot.robot.base.data.platform

import com.io.iot.robot.base.domain.robot.RobotError
import platform.Network.nw_error_domain_dns
import platform.Network.nw_error_domain_posix
import kotlin.test.Test
import kotlin.test.assertEquals

class BonjourDiscoveryTest {
    /** P5a-10。シミュレーターは許可を求めないので、返るエラーの読み方だけを確かめる。 */
    @Test
    fun onlyThePolicyErrorMeansDenied() {
        assertEquals(RobotError.NETWORK_DENIED, discoveryError(nw_error_domain_dns, -65570))
        assertEquals(RobotError.UNKNOWN, discoveryError(nw_error_domain_dns, -65563))
        assertEquals(RobotError.UNKNOWN, discoveryError(nw_error_domain_posix, -65570))
    }
}

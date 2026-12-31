package com.io.iot.robot.base.presentation

import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import com.io.iot.robot.base.presentation.connect.NetworkAccess
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** P5a-10。許可の状態を調べられない OS（iOS）での、見つからないときの案内。 */
class NetworkAccessTest {
    private val stores = FakeStores()

    private fun TestScope.connect(access: NetworkAccess) =
        appViewModel(backgroundScope, FakeGateway(), stores, FakeActions(), FakeRoutes(), FakeHistory())
            .connect
            .apply {
                setNetworkAccess(access)
                startSearch()
                runCurrent()
            }

    @Test
    fun saysDeniedOnlyWhenTheSystemSaysSo() =
        runTest {
            val connect = connect(NetworkAccess.UNKNOWN)
            stores.discovered.value = robotFailure(RobotError.NETWORK_DENIED)
            connect.startSearch()
            runCurrent()
            assertEquals(NetworkAccess.DENIED, connect.state.value.network)
            // 設定画面で許可して戻ったら、もう一度探せる
            connect.setNetworkAccess(NetworkAccess.UNKNOWN)
            assertEquals(NetworkAccess.UNKNOWN, connect.state.value.network)
        }

    @Test
    fun suggestsTheSettingWithoutAsserting() =
        runTest {
            val connect = connect(NetworkAccess.UNKNOWN)
            assertFalse(connect.state.value.accessDoubtful)
            advanceTimeBy(10_001)
            assertTrue(connect.state.value.accessDoubtful)
            assertEquals(NetworkAccess.UNKNOWN, connect.state.value.network)
        }

    /** 許可の状態が分かる OS（Android）の案内は、変えない。 */
    @Test
    fun doesNotSuggestItWhereTheAccessIsKnown() =
        runTest {
            val connect = connect(NetworkAccess.GRANTED)
            advanceTimeBy(10_001)
            assertTrue(connect.state.value.notFound)
            assertFalse(connect.state.value.accessDoubtful)
            assertTrue(connect.state.value.accessReadable)
        }
}

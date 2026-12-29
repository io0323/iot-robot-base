package com.io.iot.robot.base.domain.safety

import com.io.iot.robot.base.domain.robot.FakeGateway
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class EmergencyStopTest {
    private var count = 0

    @Test
    fun sendsAtOnceWithoutTheLease() =
        runTest {
            val gateway = FakeGateway { currentTime }
            val stop = EmergencyStopUseCase(gateway, { "id-${++count}" }, backgroundScope)
            stop()
            runCurrent()
            assertEquals(listOf<Pair<Long, RobotRequest>>(0L to RobotRequest.EmergencyStop("id-1")), gateway.requests)
            assertEquals(EmergencyStopState.READY, stop.state.value)
            stop()
            runCurrent()
            assertEquals(
                "id-2",
                gateway.requests
                    .last()
                    .second.requestId,
            )
        }

    @Test
    fun resendsTheSameRequestAndWarnsAfterOneSecond() =
        runTest {
            val gateway = FakeGateway { currentTime }
            // 応答が来ない場合と、失敗がすぐ返る場合
            gateway.answer = { if (currentTime < 600) awaitCancellation() else robotFailure(RobotError.NOT_CONNECTED) }
            val stop = EmergencyStopUseCase(gateway, { "id-${++count}" }, backgroundScope)
            stop()
            stop()
            advanceTimeBy(999)
            assertEquals(EmergencyStopState.SENDING, stop.state.value)
            advanceTimeBy(1002)
            assertEquals(EmergencyStopState.NOT_DELIVERED, stop.state.value)
            assertEquals((0L..2000 step 200).toList(), gateway.requests.map { it.first })
            assertEquals(setOf("id-1"), gateway.requests.map { it.second.requestId }.toSet())

            gateway.answer = { Result.success(Unit) }
            advanceTimeBy(200)
            assertEquals(EmergencyStopState.READY, stop.state.value)
            advanceTimeBy(1000)
            assertEquals(12, gateway.requests.size)
        }

    @Test
    fun stopsSendingOnlyWhenCancelled() =
        runTest {
            val gateway = FakeGateway { currentTime }
            gateway.answer = { awaitCancellation() }
            val stop = EmergencyStopUseCase(gateway, { "id" }, backgroundScope)
            stop()
            advanceTimeBy(1500)
            stop.cancel()
            runCurrent()
            val sent = gateway.requests.size
            advanceTimeBy(1000)
            assertEquals(sent, gateway.requests.size)
            assertEquals(EmergencyStopState.READY, stop.state.value)
        }
}

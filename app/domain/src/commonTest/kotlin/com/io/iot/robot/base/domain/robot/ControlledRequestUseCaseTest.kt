package com.io.iot.robot.base.domain.robot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ControlledRequestUseCaseTest {
    private val gateway = FakeGateway()
    private var count = 0
    private val requests = ControlledRequestUseCase(gateway) { "id-${++count}" }
    private val sent get() = gateway.requests.map { it.second }

    private val operations =
        listOf(
            suspend { requests.startManual() } to RobotRequest.StartMode("id-2", Mode.MANUAL),
            suspend { requests.acknowledge(setOf(StopReason.COMM_LOST)) } to
                RobotRequest.AcknowledgeStop("id-2", setOf(StopReason.COMM_LOST)),
            suspend { requests.release() } to RobotRequest.ReleaseEmergencyStop("id-2"),
        )

    @Test
    fun takesTheLeaseFirst() =
        runTest {
            for (controller in listOf(Controller.NONE, Controller.OTHER)) {
                for ((operation, expected) in operations) {
                    count = 0
                    gateway.requests.clear()
                    gateway.status.value = robotStatus(controller = controller)
                    assertTrue(operation().isSuccess)
                    assertEquals(listOf(RobotRequest.AcquireControl("id-1"), expected), sent)
                }
            }
        }

    @Test
    fun waitsForTheLeaseBeforeTheRequest() =
        runTest {
            val acquired = CompletableDeferred<Result<Unit>>()
            gateway.answer = { if (it is RobotRequest.AcquireControl) acquired.await() else Result.success(Unit) }
            launch { requests.startManual() }
            runCurrent()
            assertIs<RobotRequest.AcquireControl>(sent.single())
            acquired.complete(Result.success(Unit))
            runCurrent()
            assertIs<RobotRequest.StartMode>(sent.last())
        }

    @Test
    fun doesNotTakeTheLeaseAgain() =
        runTest {
            gateway.status.value = robotStatus(controller = Controller.SELF)
            requests.startManual()
            assertEquals(listOf<RobotRequest>(RobotRequest.StartMode("id-1", Mode.MANUAL)), sent)
        }

    @Test
    fun sendsNothingElseWhenAnotherDeviceDrives() =
        runTest {
            gateway.answer = { robotFailure(RobotError.CONTROL_BUSY) }
            for ((operation, _) in operations) {
                gateway.requests.clear()
                assertEquals(RobotError.CONTROL_BUSY, operation().robotError)
                assertIs<RobotRequest.AcquireControl>(sent.single())
            }
        }

    @Test
    fun takesTheLeaseWhenTheStatusIsUnknown() =
        runTest {
            gateway.status.value = null
            requests.release()
            assertIs<RobotRequest.AcquireControl>(sent.first())
        }
}

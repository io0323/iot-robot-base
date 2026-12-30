package com.io.iot.robot.base.domain.robot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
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
            suspend { requests.startPatrol(3) } to RobotRequest.StartMode("id-2", Mode.PATROL, routeRevision = 3),
            suspend { requests.stopPatrol() } to RobotRequest.StopMode("id-2"),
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

    @Test
    fun startsAnAction() =
        runTest {
            requests.startAction("joy")
            assertEquals(RobotRequest.StartMode("id-2", Mode.ACTION, "joy"), sent.last())
        }

    @Test
    fun returnsTheLeaseEvenBeforeTheStatusShowsIt() =
        runTest {
            // status は NONE のまま。確認だけを行った直後に、画面を離れた
            requests.acknowledge(setOf(StopReason.COMM_LOST))
            requests.finish(stopMode = false)
            assertIs<RobotRequest.ReleaseControl>(sent.last())
            // 返した後は、もう送らない
            requests.finish(stopMode = false)
            assertEquals(1, sent.count { it is RobotRequest.ReleaseControl })
        }

    @Test
    fun takesTheLeaseAgainWhenTheStatusIsBehind() =
        runTest {
            gateway.status.value = robotStatus(controller = Controller.SELF)
            requests.finish(stopMode = true)
            assertIs<RobotRequest.StopMode>(sent[0])
            assertIs<RobotRequest.ReleaseControl>(sent[1])
            // 返す前の status が残っている間に、もう一度始めた
            requests.startManual()
            assertIs<RobotRequest.AcquireControl>(sent[2])
            assertIs<RobotRequest.StartMode>(sent[3])
        }

    @Test
    fun returnsTheLeaseWhenTheRequestWasCancelled() =
        runTest {
            gateway.answer = { if (it is RobotRequest.AcquireControl) awaitCancellation() else Result.success(Unit) }
            val job = launch { requests.release() }
            runCurrent()
            job.cancel()
            requests.finish(stopMode = false)
            assertIs<RobotRequest.ReleaseControl>(sent.last())
        }

    @Test
    fun returnsNothingThatItDoesNotHold() =
        runTest {
            gateway.answer = { robotFailure(RobotError.CONTROL_BUSY) }
            requests.startManual()
            requests.finish(stopMode = false)
            assertEquals(1, sent.size)
        }

    @Test
    fun aNewStartWaitsUntilTheLeaseIsReturned() =
        runTest {
            gateway.status.value = robotStatus(controller = Controller.SELF)
            val stopped = CompletableDeferred<Result<Unit>>()
            gateway.answer = { if (it is RobotRequest.StopMode) stopped.await() else Result.success(Unit) }
            launch { requests.finish(stopMode = true) }
            runCurrent()
            launch { requests.startManual() }
            runCurrent()
            assertEquals(1, sent.size)
            stopped.complete(Result.success(Unit))
            runCurrent()
            assertIs<RobotRequest.ReleaseControl>(sent[1])
            assertIs<RobotRequest.AcquireControl>(sent[2])
            assertIs<RobotRequest.StartMode>(sent[3])
        }
}

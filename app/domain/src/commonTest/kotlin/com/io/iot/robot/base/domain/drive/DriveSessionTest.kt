package com.io.iot.robot.base.domain.drive

import com.io.iot.robot.base.domain.robot.FakeGateway
import com.io.iot.robot.base.domain.robot.robotStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DriveSessionTest {
    private val stick = MutableStateFlow(StickInput.CENTER)
    private val forward = StickInput(x = 0.0, y = 1.0)

    private fun TestScope.gateway() = FakeGateway { currentTime }

    @Test
    fun repeatsEvery100MsWithoutChanges() =
        runTest {
            val gateway = gateway()
            val session = launch { DriveSessionUseCase(gateway)(stick, 0.3) }
            advanceTimeBy(351)
            assertEquals(listOf(0L, 100, 200, 300), gateway.drives.map { it.first })
            session.cancelAndJoin()
        }

    @Test
    fun sendsChangesAtOnceButNotWithin50Ms() =
        runTest {
            val gateway = gateway()
            val session = launch { DriveSessionUseCase(gateway)(stick, 0.3) }
            advanceTimeBy(20)
            stick.value = forward
            advanceTimeBy(100)
            // 50 ms を過ぎてからの変化は、待たずに送る
            advanceTimeBy(5)
            stick.value = StickInput.CENTER
            runCurrent()
            assertEquals(listOf(0L, 50, 125), gateway.drives.map { it.first })
            assertEquals(listOf(0.0, 0.3, 0.0), gateway.drives.map { it.second.linearMps })
            session.cancelAndJoin()
        }

    @Test
    fun endsWithZeroWhenCancelled() =
        runTest {
            val gateway = gateway()
            stick.value = forward
            val session = launch { DriveSessionUseCase(gateway)(stick, 0.3) }
            advanceTimeBy(210)
            session.cancelAndJoin()
            assertEquals(DriveCommand.ZERO, gateway.drives.last().second)
            val count = gateway.drives.size
            advanceTimeBy(1000)
            assertEquals(count, gateway.drives.size)
        }

    @Test
    fun headMovesOnlyWhileTilted() =
        runTest {
            val gateway = gateway()
            gateway.status.value = robotStatus().copy(headPanDeg = 10.0, headTiltDeg = 43.0)
            val session = launch { HeadSessionUseCase(gateway)(stick) }
            advanceTimeBy(500)
            assertTrue(gateway.heads.isEmpty())
            stick.value = StickInput(x = 1.0, y = 1.0)
            advanceTimeBy(201)
            stick.value = StickInput.CENTER
            advanceTimeBy(1000)
            // 今の角度から始め、右は負の向き、上は上限で止める
            assertEquals(
                listOf(HeadCommand(4.0, 45.0), HeadCommand(-2.0, 45.0), HeadCommand(-8.0, 45.0)),
                gateway.heads.map { it.second },
            )
            session.cancelAndJoin()
        }

    @Test
    fun headIsCenteredUntilTheAngleIsKnown() =
        runTest {
            val gateway = gateway()
            gateway.status.value = robotStatus().copy(headPanDeg = null, headTiltDeg = null)
            stick.value = StickInput(x = -1.0, y = 0.0)
            val session = launch { HeadSessionUseCase(gateway)(stick) }
            advanceTimeBy(501)
            // 中央だけを送り、倒していた分をためない
            assertEquals(setOf(HeadCommand(0.0, 0.0)), gateway.heads.map { it.second }.toSet())
            gateway.status.value = robotStatus()
            advanceTimeBy(100)
            assertEquals(HeadCommand(6.0, 0.0), gateway.heads.last().second)
            session.cancelAndJoin()
        }
}

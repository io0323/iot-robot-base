package com.io.iot.robot.base.domain.patrol

import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class HistoryUseCaseTest {
    private val history = FakeHistory()
    private val useCase = HistoryUseCase(history, history)
    private val robot = PairedRobot("robot-1", "ロボット", "192.168.0.5", 8080)

    /** r1 が最も古い。それぞれに写真が1枚ある。 */
    private fun addRuns(numbers: IntRange) =
        numbers.forEach {
            val visit = patrolVisit(0, "p$it", atMs = it * 1000L)
            history.onRobot += RunDetails(patrolRun("r$it", atMs = it * 1000L), listOf(visit))
        }

    private fun newestFirst() = history.cached.keys.sortedByDescending { history.orders.getValue(it) }

    @Test
    fun readsEveryPageAndPhoto() =
        runTest {
            addRuns(1..5)
            val left = mutableListOf<Int>()
            assertTrue(useCase.sync(robot) { left += it }.isSuccess)
            assertEquals(listOf("r5", "r4", "r3", "r2", "r1"), newestFirst())
            assertEquals(listOf("runs null", "runs r4", "runs r2"), history.calls.filter { it.startsWith("runs") })
            assertEquals(listOf("p5", "p4", "p3", "p2", "p1"), history.photos.keys.toList())
            assertEquals(listOf(5, 4, 3, 2, 1), left)
        }

    @Test
    fun readsOnlyWhatIsNewOrWasNotFinished() =
        runTest {
            addRuns(1..2)
            history.onRobot += RunDetails(patrolRun("r3", result = null), emptyList())
            useCase.sync(robot)
            history.onRobot[2] = RunDetails(patrolRun("r3"), listOf(patrolVisit(0, "p3")))
            addRuns(4..4)
            history.calls.clear()
            useCase.sync(robot)
            assertEquals(listOf("run r4", "run r3"), history.calls.filter { it.startsWith("run ") })
            assertEquals(setOf("p1", "p2", "p3", "p4"), history.photos.keys)
            assertEquals(listOf("r4", "r3", "r2", "r1"), newestFirst())
        }

    /** P4b-09。 */
    @Test
    fun removesWhatTheRobotDeletedOnlyAfterReadingEverything() =
        runTest {
            addRuns(1..5)
            useCase.sync(robot)
            history.onRobot.removeAll { it.run.id == "r1" }
            for (broken in listOf("runs null", "runs r4", "run r6")) {
                if (broken == "run r6") addRuns(6..6)
                history.failure = { call -> RobotError.NOT_CONNECTED.takeIf { call == broken } }
                assertEquals(RobotError.NOT_CONNECTED, useCase.sync(robot).robotError, broken)
                assertTrue("r1" in history.cached, broken)
            }
            history.failure = { null }
            assertTrue(useCase.sync(robot).isSuccess)
            assertEquals(listOf("r6", "r5", "r4", "r3", "r2"), newestFirst())
        }

    @Test
    fun keepsWhatWasReadBeforeAFailure() =
        runTest {
            addRuns(1..5)
            history.failure = { call -> RobotError.NOT_CONNECTED.takeIf { call == "run r2" } }
            assertTrue(useCase.sync(robot).isFailure)
            assertEquals(listOf("r5", "r4", "r3"), newestFirst())
            history.failure = { null }
            addRuns(6..6)
            history.calls.clear()
            assertTrue(useCase.sync(robot).isSuccess)
            assertEquals(listOf("run r6", "run r2", "run r1"), history.calls.filter { it.startsWith("run ") })
            assertEquals(listOf("r6", "r5", "r4", "r3", "r2", "r1"), newestFirst())
        }

    @Test
    fun aRunDeletedWhileReadingIsSkipped() =
        runTest {
            addRuns(1..3)
            history.failure = { call -> RobotError.NOT_FOUND.takeIf { call == "run r3" || call == "photo p2" } }
            assertTrue(useCase.sync(robot).isSuccess)
            assertEquals(listOf("r2", "r1"), newestFirst())
            // 1枚がなくても、ほかの写真は取り込む
            assertEquals(setOf("p1"), history.photos.keys)
        }

    /** P4b-08。 */
    @Test
    fun aBrokenPhotoIsReadAgainNextTime() =
        runTest {
            addRuns(1..3)
            history.failure = { call -> RobotError.NOT_CONNECTED.takeIf { call == "photo p2" } }
            assertEquals(RobotError.NOT_CONNECTED, useCase.sync(robot).robotError)
            assertEquals(setOf("p3"), history.photos.keys)
            history.failure = { null }
            assertTrue(useCase.sync(robot).isSuccess)
            assertEquals(setOf("p1", "p2", "p3"), history.photos.keys)
        }

    @Test
    fun aFullPhoneIsReported() =
        runTest {
            addRuns(1..2)
            history.failure = { call -> RobotError.STORAGE_FAILED.takeIf { call == "keep p2" } }
            assertEquals(RobotError.STORAGE_FAILED, useCase.sync(robot).robotError)
            for (step in listOf("start", "save", "finish", "missing")) {
                history.failure = { call -> RobotError.STORAGE_FAILED.takeIf { call == step } }
                assertEquals(RobotError.STORAGE_FAILED, useCase.sync(robot).robotError, step)
            }
        }

    @Test
    fun doesNotReadPhotosThatWouldBeRemovedAtOnce() =
        runTest {
            addRuns(1..2)
            history.otherBytes = PhotoLimit.TOTAL_BYTES - PhotoLimit.ONE_BYTES - 50
            assertTrue(useCase.sync(robot).isSuccess)
            assertEquals(setOf("p2"), history.photos.keys)
            assertFalse("photo p1" in history.calls)
        }

    @Test
    fun aListThatDoesNotAdvanceIsAFailure() =
        runTest {
            val stuck =
                object : HistoryApi by history {
                    override suspend fun runs(
                        robot: PairedRobot,
                        before: String?,
                    ) = Result.success(RunPage(listOf(patrolRun("r1")), next = "r1"))
                }
            addRuns(1..1)
            assertEquals(RobotError.UNKNOWN, HistoryUseCase(stuck, history).sync(robot).robotError)
        }

    @Test
    fun deletesTheCopyOnlyWhenTheRobotDid() =
        runTest {
            addRuns(1..2)
            useCase.sync(robot)
            for (error in listOf(RobotError.INVALID_STATE, RobotError.NOT_CONNECTED)) {
                history.failure = { call -> error.takeIf { call == "delete" } }
                assertEquals(error, useCase.deleteAll(robot).robotError)
                assertEquals(2, history.cached.size)
            }
            history.failure = { null }
            assertTrue(useCase.deleteAll(robot).isSuccess)
            assertTrue(history.cached.isEmpty() && history.photos.isEmpty())
        }

    @Test
    fun onlyOneRunsAtATime() =
        runTest {
            addRuns(1..1)
            val gate = CompletableDeferred<Unit>()
            val slow =
                object : HistoryApi by history {
                    override suspend fun runs(
                        robot: PairedRobot,
                        before: String?,
                    ) = gate.await().let { history.runs(robot, before) }
                }
            val slowCase = HistoryUseCase(slow, history)
            launch { slowCase.sync(robot) }
            launch { slowCase.sync(robot) }
            val deleting = launch { slowCase.deleteAll(robot) }
            runCurrent()
            assertEquals(listOf("start"), history.calls)
            gate.complete(Unit)
            deleting.join()
            // 消した後に、前の取り込みが書き戻さない
            assertTrue(history.cached.isEmpty())
            assertEquals("remove", history.calls.last())
        }

    @Test
    fun noticesUnsavedWaypoints() {
        fun details(
            result: RunResult?,
            vararg seqs: Int,
        ) = RunDetails(patrolRun("r", result), seqs.map { patrolVisit(it) })
        assertFalse(details(RunResult.COMPLETED, 0, 1).lacksVisits(total = 2))
        assertTrue(details(RunResult.COMPLETED, 0).lacksVisits(total = 2))
        assertTrue(details(RunResult.RETURN_FAILED).lacksVisits(total = 1))
        // 途中で終わった巡回では、番号が飛んでいるときだけ
        assertFalse(details(RunResult.CANCELLED, 0).lacksVisits(total = 2))
        assertTrue(details(RunResult.CANCELLED, 1).lacksVisits(total = 3))
        assertTrue(details(RunResult.COMPLETED, 0, 2).lacksVisits())
        assertFalse(details(RunResult.COMPLETED).lacksVisits())
    }
}

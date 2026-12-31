package com.io.iot.robot.base.presentation

import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import com.io.iot.robot.base.presentation.app.AppViewModel
import com.io.iot.robot.base.presentation.app.Screen
import com.io.iot.robot.base.presentation.common.RobotTab
import com.io.iot.robot.base.presentation.common.dateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class HistoryViewModelTest {
    private val gateway = FakeGateway()
    private val history = FakeHistory().apply { onRobot += listOf(run("run-2"), run("run-1")) }

    private fun TestScope.opened(): AppViewModel =
        appViewModel(backgroundScope, gateway, history = history).also {
            it.connect.open(robot)
            runCurrent()
            gateway.connection.value = ConnectionState.Connected(20)
            gateway.status.value = status()
            it.openTab(RobotTab.HISTORY)
            runCurrent()
        }

    private val AppViewModel.now get() = history.state.value

    @Test
    fun openingTheTabReadsRunsAndPhotos() =
        runTest {
            val app = opened()
            assertEquals(
                listOf("run-2", "run-1"),
                app.now.history.runs
                    .map { it.details.run.id },
            )
            assertFalse(app.now.syncing)
            app.history.openRun("run-1")
            runCurrent()
            assertEquals(setOf("photo-0", "photo-1"), app.now.photos.keys)
            assertEquals(setOf("photo-0", "photo-1"), history.opened)
            app.back()
            runCurrent()
            assertNull(app.now.openedId)
            assertEquals(emptySet(), history.opened)
        }

    @Test
    fun photosArrivingWhileOpenAreShown() =
        runTest {
            val photo = CompletableDeferred<Result<Unit>>()
            history.answer = { if (it == "photo") photo.await() else Result.success(Unit) }
            val app = opened()
            assertEquals(4, app.now.photosLeft)
            app.history.openRun("run-2")
            runCurrent()
            assertTrue(app.now.photos.isEmpty())
            photo.complete(Result.success(Unit))
            runCurrent()
            assertEquals(2, app.now.photos.size)
            assertNull(app.now.photosLeft)
        }

    @Test
    fun leavingForTheDriveScreenStopsReading() =
        runTest {
            history.answer = { if (it == "photo") awaitCancellation() else Result.success(Unit) }
            val app = opened()
            assertTrue(app.now.syncing)
            app.openTab(RobotTab.DRIVE)
            runCurrent()
            assertFalse(app.now.syncing)
            history.answer = { Result.success(Unit) }
            app.openTab(RobotTab.HISTORY)
            runCurrent()
            assertFalse(app.now.syncing)
            assertTrue(
                app.now.history.runs
                    .all { it.photoIds.size == 2 },
            )
        }

    @Test
    fun aFailureKeepsWhatWasRead() =
        runTest {
            val app = opened()
            history.answer = { robotFailure(RobotError.NO_RESPONSE) }
            app.history.sync(robot)
            runCurrent()
            assertEquals(RobotError.NO_RESPONSE, app.now.failure)
            assertEquals(2, app.now.history.runs.size)
        }

    @Test
    fun theHistoryCanBeReadWithoutAConnection() =
        runTest {
            history.cache(listOf(run().withPhotos("photo-0")))
            val app = appViewModel(backgroundScope, gateway, history = history)
            app.openHistory(robot)
            runCurrent()
            assertEquals(Screen.HISTORY, app.state.value.screen)
            assertNull(app.state.value.robot)
            assertEquals(1, app.now.history.runs.size)
            app.history.openRun("run-1")
            runCurrent()
            assertEquals(setOf("photo-0"), app.now.photos.keys)
            app.back()
            runCurrent()
            assertEquals(Screen.HISTORY, app.state.value.screen)
            app.back()
            runCurrent()
            assertEquals(Screen.CONNECT, app.state.value.screen)
        }

    @Test
    fun deletingRemovesBothOnlyWhenTheRobotDid() =
        runTest {
            val app = opened()
            app.openSettings()
            for (error in listOf(RobotError.INVALID_STATE, RobotError.NO_RESPONSE)) {
                history.answer = { robotFailure(error) }
                app.history.askDelete(true)
                app.history.deleteAll(robot)
                runCurrent()
                assertEquals(error, app.now.deleteFailure)
                assertFalse(app.now.deleted)
                assertEquals(2, app.now.history.runs.size)
            }
            history.answer = { Result.success(Unit) }
            app.history.askDelete(true)
            app.history.deleteAll(robot)
            runCurrent()
            assertTrue(app.now.deleted)
            assertTrue(
                app.now.history.runs
                    .isEmpty(),
            )
            assertEquals(listOf("robot-1"), history.removed)
        }

    @Test
    fun deletingDoesNotWaitForPhotos() =
        runTest {
            history.answer = { if (it == "photo") awaitCancellation() else Result.success(Unit) }
            val app = opened()
            app.history.deleteAll(robot)
            runCurrent()
            assertTrue(app.now.deleted)
            assertFalse(app.now.syncing)
        }

    @Test
    fun datesUseTheGivenZone() {
        assertEquals("1970/01/01 09:05", dateTime(300_000, TimeZone.of("Asia/Tokyo")))
    }
}

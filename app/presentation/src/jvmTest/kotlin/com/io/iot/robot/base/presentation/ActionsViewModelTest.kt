package com.io.iot.robot.base.presentation

import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionDraft
import com.io.iot.robot.base.domain.action.ActionEnding
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotEvent
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.robotFailure
import com.io.iot.robot.base.presentation.actions.ActionFailure
import com.io.iot.robot.base.presentation.actions.ActionOperation
import com.io.iot.robot.base.presentation.app.AppViewModel
import com.io.iot.robot.base.presentation.app.Screen
import com.io.iot.robot.base.presentation.common.RobotTab
import com.io.iot.robot.base.presentation.drive.DriveIntent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ActionsViewModelTest {
    private val gateway = FakeGateway()
    private val actions = FakeActions()
    private val nod = ActionDefinition("nod", "うなずく", 1200)
    private val wave = ActionDefinition("wave", "手を振る", 1000)

    private fun TestScope.connected(): AppViewModel {
        actions.saved += listOf(nod, wave)
        return appViewModel(backgroundScope, gateway, actions = actions).also {
            it.connect.open(robot)
            runCurrent()
            gateway.connection.value = ConnectionState.Connected(20)
            gateway.status.value = status()
            it.openTab(RobotTab.ACTIONS)
            runCurrent()
        }
    }

    private fun TestScope.playing(): AppViewModel =
        connected().also {
            it.actions.play(nod)
            runCurrent()
            assertEquals("うなずく", it.actions.state.value.playing)
            assertFalse(it.actions.state.value.starting)
        }

    private fun finished(code: String?) = gateway.events.tryEmit(RobotEvent(0, "action.finished", code, "nod"))

    private fun idle() {
        gateway.status.value = gateway.status.value?.copy(mode = Mode.IDLE)
    }

    @Test
    fun takesTheLeaseAndPlays() =
        runTest {
            val app = playing()
            assertIs<RobotRequest.AcquireControl>(gateway.requests[0])
            val start = assertIs<RobotRequest.StartMode>(gateway.requests[1])
            assertEquals(Mode.ACTION to "nod", start.mode to start.actionId)
            // 知らせが来ても、mode が変わるまでは終わったとみなさない
            finished("completed")
            advanceTimeBy(5000)
            assertEquals("うなずく", app.actions.state.value.playing)
            idle()
            runCurrent()
            assertNull(app.actions.state.value.playing)
            assertEquals(
                ActionEnding.COMPLETED,
                app.actions.state.value.ended
                    ?.ending,
            )
            // 続けて再生できるように、操縦権は持ったまま
            assertEquals(2, gateway.requests.size)
        }

    @Test
    fun tellsHowItEnded() =
        runTest {
            val app = connected()
            for (ending in ActionEnding.entries - ActionEnding.UNKNOWN) {
                app.actions.play(nod)
                runCurrent()
                idle()
                // 知らせの方が遅れて届いた
                advanceTimeBy(300)
                finished(ending.name.lowercase())
                runCurrent()
                assertEquals(
                    ending,
                    app.actions.state.value.ended
                        ?.ending,
                )
            }
        }

    @Test
    fun aLostNoticeDoesNotKeepItPlaying() =
        runTest {
            val app = playing()
            idle()
            advanceTimeBy(1100)
            assertNull(app.actions.state.value.playing)
            assertEquals(
                ActionEnding.UNKNOWN,
                app.actions.state.value.ended
                    ?.ending,
            )

            app.actions.play(nod)
            runCurrent()
            gateway.connection.value = ConnectionState.Reconnecting(1)
            runCurrent()
            assertEquals(
                ActionEnding.DISCONNECTED,
                app.actions.state.value.ended
                    ?.ending,
            )
            // つながり直しても、続きを始めない
            val sent = gateway.requests.size
            gateway.connection.value = ConnectionState.Connected(20)
            advanceTimeBy(5000)
            assertEquals(sent, gateway.requests.size)
        }

    @Test
    fun playsOnlyWhenIdleAndSafe() =
        runTest {
            val app = connected()
            for (bad in listOf(
                status(mode = Mode.MANUAL),
                status(mode = Mode.PATROL),
                status(mode = Mode.ACTION, controller = Controller.OTHER),
                status(mode = Mode.UNKNOWN),
                status(safety = SafetyState.SAFE_STOP),
                status(safety = SafetyState.E_STOP),
                status(safety = SafetyState.UNKNOWN),
                null,
            )) {
                gateway.status.value = bad
                runCurrent()
                assertFalse(app.actions.state.value.canPlay, "$bad")
                app.actions.play(nod)
                runCurrent()
                assertTrue(gateway.requests.isEmpty(), "$bad")
            }
            gateway.status.value = status()
            gateway.connection.value = ConnectionState.Reconnecting(1)
            app.actions.play(nod)
            runCurrent()
            assertTrue(gateway.requests.isEmpty())
        }

    @Test
    fun stopKeepsTheLease() =
        runTest {
            val app = playing()
            app.actions.stop()
            finished("cancelled")
            runCurrent()
            assertIs<RobotRequest.StopMode>(gateway.requests.last())
            assertEquals(
                ActionEnding.CANCELLED,
                app.actions.state.value.ended
                    ?.ending,
            )
            assertEquals(Controller.SELF, gateway.status.value?.controller)
            assertTrue(app.actions.state.value.canPlay)
        }

    @Test
    fun leavingStopsAndReturnsTheLease() =
        runTest {
            val leaving =
                listOf<(AppViewModel) -> Unit>(
                    { it.onBackground() },
                    { it.openTab(RobotTab.DRIVE) },
                    { it.back() },
                    { it.openSettings() },
                    {
                        it.editAction(
                            it.actions.state.value.items
                                .last(),
                        )
                    },
                )
            for (leave in leaving) {
                gateway.requests.clear()
                val app = playing()
                leave(app)
                runCurrent()
                assertIs<RobotRequest.StopMode>(gateway.requests[gateway.requests.size - 2])
                assertIs<RobotRequest.ReleaseControl>(gateway.requests.last())
                assertNull(app.actions.state.value.playing)
                val sent = gateway.requests.size
                advanceTimeBy(5000)
                assertEquals(sent, gateway.requests.size)
                actions.saved.clear()
            }
        }

    @Test
    fun leavingAfterItEndedReturnsTheLease() =
        runTest {
            val app = playing()
            finished("completed")
            idle()
            runCurrent()
            app.onBackground()
            runCurrent()
            assertIs<RobotRequest.ReleaseControl>(gateway.requests.last())
            assertEquals(0, gateway.requests.count { it is RobotRequest.StopMode })
        }

    @Test
    fun backgroundWhileStartingStopsWhatMayHaveStarted() =
        runTest {
            val app = connected()
            val started = CompletableDeferred<Result<Unit>>()
            gateway.answer = { if (it is RobotRequest.StartMode) started.await() else Result.success(Unit) }
            app.actions.play(nod)
            runCurrent()
            assertTrue(app.actions.state.value.starting)
            app.onBackground()
            runCurrent()
            assertTrue(gateway.requests.any { it is RobotRequest.StopMode })
            assertIs<RobotRequest.ReleaseControl>(gateway.requests.last())
        }

    @Test
    fun anUnansweredStartCanStillBeStopped() =
        runTest {
            val app = connected()
            gateway.answer =
                { if (it is RobotRequest.StartMode) robotFailure(RobotError.NO_RESPONSE) else Result.success(Unit) }
            app.actions.play(nod)
            runCurrent()
            assertEquals(ActionFailure(ActionOperation.PLAY, RobotError.NO_RESPONSE), app.actions.state.value.failure)
            assertNull(app.actions.state.value.ended)
            gateway.status.value = status(mode = Mode.ACTION, controller = Controller.SELF)
            runCurrent()
            assertTrue(app.actions.state.value.canStop)
            app.onBackground()
            runCurrent()
            assertIs<RobotRequest.StopMode>(gateway.requests[gateway.requests.size - 2])

            // ほかの端末の再生は、緊急停止でしか止めない
            gateway.requests.clear()
            gateway.status.value = status(mode = Mode.ACTION, controller = Controller.OTHER)
            runCurrent()
            assertTrue(app.actions.state.value.active && !app.actions.state.value.canStop)
            app.onBackground()
            runCurrent()
            assertTrue(gateway.requests.isEmpty())
        }

    @Test
    fun movingFromDrivingToActionsEndsDriving() =
        runTest {
            val app = connected()
            app.openTab(RobotTab.DRIVE)
            runCurrent()
            app.drive.handle(DriveIntent.Start)
            advanceTimeBy(300)
            assertEquals(Mode.MANUAL, gateway.status.value?.mode)
            app.openTab(RobotTab.ACTIONS)
            runCurrent()
            assertEquals(1, gateway.requests.count { it is RobotRequest.StopMode })
            assertIs<RobotRequest.ReleaseControl>(gateway.requests.last())
        }

    @Test
    fun showsDraftsNextToTheSavedOnes() =
        runTest {
            val edited = wave.copy(name = "変更中")
            val fresh = ActionDraft(wave.copy(id = "new"), base = null, baseRevision = null)
            actions.drafts.value = mapOf("wave" to ActionDraft(edited, wave, 1), "new" to fresh)
            val app = connected()
            val items = app.actions.state.value.items
            assertEquals(listOf("nod", "wave", "new"), items.map { it.definition.id })
            assertEquals(edited, items[1].definition)
            assertNull(items[2].saved)
            // 保存が済んで本体と同じになった下書きは、変更として出さない
            actions.drafts.value = mapOf("wave" to ActionDraft(wave, wave, 1))
            runCurrent()
            assertNull(
                app.actions.state.value.items[1]
                    .draft,
            )
        }

    @Test
    fun aReopenedDraftDoesNotHideAChangeFromAnother() =
        runTest {
            val app = connected()
            val mine = wave.copy(name = "この端末")
            // 下書きの後に変わっていなければ、版だけが違っていても続きから編集できる
            actions.drafts.value = mapOf("wave" to ActionDraft(mine, wave, null))
            runCurrent()
            app.editAction(app.actions.state.value.items[1])
            assertEquals(
                1,
                app.edit.state.value
                    ?.baseRevision,
            )

            // 下書きの後に変わっていたら、元の版のまま保存して断られる
            actions.saveFromAnother(wave.copy(name = "ほかの端末"))
            actions.drafts.value = mapOf("wave" to ActionDraft(mine, wave, 1))
            app.actions.refresh()
            runCurrent()
            app.editAction(
                app.actions.state.value.items
                    .first { it.definition.id == "wave" },
            )
            app.edit.save()
            runCurrent()
            assertEquals(
                true,
                app.edit.state.value
                    ?.conflict,
            )
            assertEquals("ほかの端末", actions.saved.last().name)
        }

    @Test
    fun deletesOnlyOwnActions() =
        runTest {
            val app = connected()
            val (builtin, own) = app.actions.state.value.items
            app.actions.delete(builtin)
            runCurrent()
            assertEquals(2, actions.saved.size)

            actions.answer = { robotFailure(RobotError.ACTION_IN_USE) }
            app.actions.askDelete("wave")
            app.actions.delete(own)
            runCurrent()
            assertEquals(
                ActionOperation.DELETE,
                app.actions.state.value.failure
                    ?.operation,
            )
            assertEquals(2, app.actions.state.value.items.size)

            actions.answer = { Result.success(Unit) }
            actions.drafts.value = mapOf("wave" to ActionDraft(wave.copy(name = "x"), wave, 1))
            app.actions.delete(own)
            runCurrent()
            assertEquals(listOf(nod), actions.saved)
            assertTrue(actions.drafts.value.isEmpty())
            assertEquals(1, app.actions.state.value.items.size)
            assertNull(app.actions.state.value.confirmingDelete)
        }

    @Test
    fun aFailedListIsExplained() =
        runTest {
            val app = connected()
            actions.answer = { robotFailure(RobotError.NOT_CONNECTED) }
            app.actions.refresh()
            runCurrent()
            assertEquals(ActionFailure(ActionOperation.LIST, RobotError.NOT_CONNECTED), app.actions.state.value.failure)
            // 前に読んだ一覧は残す
            assertEquals(2, app.actions.state.value.items.size)
            actions.answer = { Result.success(Unit) }
            app.actions.refresh()
            runCurrent()
            assertNull(app.actions.state.value.failure)
        }

    @Test
    fun duplicatesIntoANewDraft() =
        runTest {
            val app = connected()
            val nodItem = app.actions.state.value.items[0]
            app.editAction(nodItem)
            assertEquals(Screen.ACTIONS, app.state.value.screen)
            app.duplicateAction(nodItem, "のコピー")
            runCurrent()
            assertEquals(Screen.ACTION_EDIT, app.state.value.screen)
            val draft =
                actions.drafts.value.values
                    .single()
            assertEquals("うなずくのコピー", draft.definition.name)
            assertTrue(draft.definition.id != "nod" && draft.base == null)
            assertEquals(2, actions.saved.size)
        }
}

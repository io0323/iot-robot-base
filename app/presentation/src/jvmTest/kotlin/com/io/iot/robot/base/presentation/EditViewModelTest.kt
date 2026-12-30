package com.io.iot.robot.base.presentation

import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionDraft
import com.io.iot.robot.base.domain.action.ActionPoint
import com.io.iot.robot.base.domain.action.ActionRule
import com.io.iot.robot.base.domain.action.ActionTrack
import com.io.iot.robot.base.domain.action.PointRef
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import com.io.iot.robot.base.presentation.actions.ActionOperation
import com.io.iot.robot.base.presentation.edit.EditUiState
import com.io.iot.robot.base.presentation.edit.EditViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EditViewModelTest {
    private val actions = FakeActions()
    private var closed = 0
    private var copies = 0
    private val pan = listOf(ActionPoint.Head(0, 0.0), ActionPoint.Head(500, 20.0), ActionPoint.Head(1000, 0.0))
    private val wave = ActionDefinition("wave", "手を振る", 1000, pan = pan)

    private fun TestScope.editing(base: ActionDefinition? = wave): EditViewModel {
        actions.saved += wave
        return EditViewModel(actions, actions, { "copy-${++copies}" }, backgroundScope) { closed++ }.also {
            it.open(robot, wave, base, base?.let { 1 })
            runCurrent()
        }
    }

    private val EditViewModel.now: EditUiState get() = assertNotNull(state.value)

    private fun draft() = actions.drafts.value["wave"]

    private fun EditViewModel.panTimes() = now.definition.pan?.map { it.timeMs }

    @Test
    fun everyChangeIsKeptAsADraft() =
        runTest {
            val edit = editing()
            assertNull(draft())
            edit.setName("新しい名前")
            runCurrent()
            assertEquals(ActionDraft(wave.copy(name = "新しい名前"), wave, 1), draft())
            // 不合格の間も、下書きには残す
            edit.setName("")
            runCurrent()
            assertEquals("", draft()?.definition?.name)
            assertEquals(listOf(ActionRule.NAME_LENGTH), edit.now.problems.map { it.rule })
            assertFalse(edit.now.canSave)
            edit.save()
            runCurrent()
            assertEquals(listOf(wave), actions.saved)
            assertEquals(0, closed)
        }

    @Test
    fun aDragIsOneChangeAndCanPassOtherPoints() =
        runTest {
            val edit = editing()
            edit.startDrag(PointRef(ActionTrack.PAN, 0))
            edit.drag(120.0)
            edit.drag(700.0)
            assertEquals(listOf(500, 700, 1000), edit.panTimes())
            assertEquals(PointRef(ActionTrack.PAN, 1), edit.now.selected)
            // 戻すと、追い越した点の順番も戻る
            edit.drag(200.0)
            assertEquals(listOf(200, 500, 1000), edit.panTimes())
            assertEquals(PointRef(ActionTrack.PAN, 0), edit.now.selected)
            edit.undo()
            assertEquals(wave, edit.now.definition)
            assertFalse(edit.now.history.canUndo)
            // 続けて別の点を動かしたら、別の変更になる
            edit.startDrag(PointRef(ActionTrack.PAN, 0))
            edit.drag(100.0)
            edit.startDrag(PointRef(ActionTrack.PAN, 0))
            edit.drag(100.0)
            assertEquals(listOf(200, 500, 1000), edit.panTimes())
            edit.undo()
            assertEquals(listOf(100, 500, 1000), edit.panTimes())
        }

    @Test
    fun numbersCanReplaceDragging() =
        runTest {
            val edit = editing()
            edit.select(PointRef(ActionTrack.PAN, 1))
            // 0.7 と打つ途中で、0 を通る
            edit.setTime(0.0, typed = true)
            edit.setTime(700.0, typed = true)
            assertEquals(listOf(0, 700, 1000), edit.panTimes())
            edit.setTime(750.0, typed = false)
            edit.setValue(ActionPoint.Head(0, 3.0), typed = true)
            edit.setValue(ActionPoint.Head(0, 30.0), typed = true)
            assertEquals(
                ActionPoint.Head(750, 30.0),
                edit.now.definition.pan
                    ?.get(1),
            )
            edit.undo()
            assertEquals(
                ActionPoint.Head(750, 20.0),
                edit.now.definition.pan
                    ?.get(1),
            )
            edit.undo()
            assertEquals(listOf(0, 700, 1000), edit.panTimes())
            edit.undo()
            assertEquals(wave, edit.now.definition)
        }

    @Test
    fun pointsCanBeAddedAndRemoved() =
        runTest {
            val edit = editing()
            edit.add(ActionTrack.PAN, 260.0)
            assertEquals(PointRef(ActionTrack.PAN, 1), edit.now.selected)
            edit.removeSelected()
            assertEquals(wave, edit.now.definition)
            assertNull(edit.now.selected)
            edit.addAfterSelected(ActionTrack.EYES)
            assertEquals(PointRef(ActionTrack.EYES, 0), edit.now.selected)
            edit.addAfterSelected(ActionTrack.EYES)
            assertEquals(
                listOf(0, 50),
                edit.now.definition.eyes
                    ?.map { it.timeMs },
            )
        }

    @Test
    fun shorteningShowsThePointsOutside() =
        runTest {
            val edit = editing()
            edit.setDuration(600.0, typed = false)
            assertEquals(listOf(ActionRule.AFTER_END), edit.now.problems.map { it.rule })
            assertEquals(pan, edit.now.definition.pan)
            edit.setPreviewing(true)
            assertFalse(edit.now.previewing)
        }

    @Test
    fun savingRemovesTheDraft() =
        runTest {
            val edit = editing()
            edit.setName("新しい名前")
            runCurrent()
            val answer = CompletableDeferred<Result<Unit>>()
            actions.answer = { answer.await() }
            edit.save()
            runCurrent()
            // 保存している間の変更は、受け付けない
            edit.setName("途中")
            edit.requestClose()
            assertEquals("新しい名前", edit.now.definition.name)
            answer.complete(Result.success(Unit))
            runCurrent()
            assertEquals("新しい名前", actions.saved.single().name)
            assertNull(draft())
            assertEquals(1, closed)
            assertNull(edit.state.value)
        }

    @Test
    fun aFailedSaveKeepsTheWork() =
        runTest {
            val edit = editing()
            edit.setName("新しい名前")
            actions.answer = { robotFailure(RobotError.NOT_CONNECTED) }
            edit.save()
            runCurrent()
            assertEquals(ActionOperation.SAVE, edit.now.failure?.operation)
            assertFalse(edit.now.saving)
            assertEquals("新しい名前", draft()?.definition?.name)
            assertEquals(0, closed)
        }

    /** 2台で同じアクションを変えた。先に保存したのは、ほかの端末。 */
    private fun TestScope.conflicting(): EditViewModel =
        editing().also {
            actions.saveFromAnother(wave.copy(name = "ほかの端末"))
            it.setName("この端末")
            it.save()
            runCurrent()
        }

    @Test
    fun aChangeFromAnotherIsNotOverwritten() =
        runTest {
            val edit = conflicting()
            assertTrue(edit.now.conflict)
            assertFalse(edit.now.saving)
            assertFalse(edit.now.canSave)
            assertEquals("ほかの端末", actions.saved.single().name)
            assertEquals(ActionDraft(wave.copy(name = "この端末"), wave, 1), draft())
            assertEquals(0, closed)
        }

    @Test
    fun reloadingShowsTheOtherChangeAndCanBeUndone() =
        runTest {
            val edit = conflicting()
            actions.answer = { robotFailure(RobotError.NO_RESPONSE) }
            edit.reload()
            runCurrent()
            assertEquals(ActionOperation.LIST, edit.now.failure?.operation)
            assertTrue(edit.now.conflict)
            assertEquals("この端末", draft()?.definition?.name)

            actions.answer = { Result.success(Unit) }
            edit.reload()
            runCurrent()
            assertFalse(edit.now.conflict)
            assertEquals("ほかの端末", edit.now.definition.name)
            assertFalse(edit.now.changed)
            // 見たうえで、この端末の変更を選べる
            edit.undo()
            assertEquals("この端末", edit.now.definition.name)
            edit.save()
            runCurrent()
            assertEquals("この端末", actions.saved.single().name)
            assertEquals(1, closed)
        }

    @Test
    fun aDeletedActionCanBeSavedAgain() =
        runTest {
            val edit = editing()
            actions.saved.clear()
            edit.setName("この端末")
            edit.save()
            runCurrent()
            edit.reload()
            runCurrent()
            assertEquals("この端末", edit.now.definition.name)
            assertEquals(RobotError.NOT_FOUND, edit.now.failure?.error)
            edit.save()
            runCurrent()
            assertEquals("この端末", actions.saved.single().name)
        }

    @Test
    fun savesACopyBesideTheOtherChange() =
        runTest {
            val edit = conflicting()
            actions.answer = { robotFailure(RobotError.NO_RESPONSE) }
            edit.saveCopy("のコピー")
            runCurrent()
            assertTrue(edit.now.conflict)
            assertEquals("この端末", draft()?.definition?.name)
            actions.answer = { Result.success(Unit) }
            edit.saveCopy("のコピー")
            runCurrent()
            assertEquals(listOf("wave" to "ほかの端末", "copy-1" to "この端末のコピー"), actions.saved.map { it.id to it.name })
            assertNull(draft())
            assertEquals(1, closed)
        }

    @Test
    fun asksBeforeClosingWithChanges() =
        runTest {
            val edit = editing()
            edit.requestClose()
            runCurrent()
            assertEquals(1, closed)

            edit.open(robot, wave, wave, 1)
            edit.setName("x")
            edit.requestClose()
            runCurrent()
            assertTrue(edit.now.confirmingClose)
            assertEquals(1, closed)
            edit.continueEditing()
            assertFalse(edit.now.confirmingClose)

            edit.requestClose()
            edit.keepAndClose()
            runCurrent()
            assertEquals(2, closed)
            assertEquals("x", draft()?.definition?.name)

            edit.open(robot, wave.copy(name = "x"), wave, 1)
            edit.requestClose()
            edit.discard()
            runCurrent()
            assertEquals(3, closed)
            assertNull(draft())
        }

    @Test
    fun aDraftThatCannotBeKeptDoesNotClose() =
        runTest {
            val edit = editing()
            actions.stored = robotFailure(RobotError.STORAGE_FAILED)
            edit.setName("x")
            runCurrent()
            assertEquals(ActionOperation.DRAFT, edit.now.failure?.operation)
            edit.keepAndClose()
            runCurrent()
            assertEquals(0, closed)
            // 保存できるようになったら、案内を消して続けて残す
            actions.stored = Result.success(Unit)
            edit.setName("xy")
            runCurrent()
            assertNull(edit.now.failure)
            assertEquals("xy", draft()?.definition?.name)
        }
}

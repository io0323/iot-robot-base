package com.io.iot.robot.base.data

import com.io.iot.robot.base.domain.patrol.CachedHistory
import com.io.iot.robot.base.domain.patrol.Route
import com.io.iot.robot.base.domain.patrol.RouteHome
import com.io.iot.robot.base.domain.patrol.RunResult
import com.io.iot.robot.base.domain.patrol.Waypoint
import com.io.iot.robot.base.domain.patrol.problems
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.PatrolPhase
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.robotError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

private fun waypoint(
    markerId: Int,
    name: String,
) = Waypoint("e2e-$markerId", name, markerId, tempMin = 5.0, tempMax = 40.0, null, null, "warn")

/** 巡回の通し。2台の端末を、アプリと同じ部品で動かす。 */
internal class PatrolE2e(
    private val first: Device,
    private val second: Device,
    private val robot: PairedRobot,
    private val enterRoom: suspend () -> Unit,
    private val fault: suspend (String) -> Unit,
    private val staysStill: suspend (Long) -> Unit,
) {
    private suspend fun Device.cached(): CachedHistory = stored.history(robot.robotId).first()

    private fun Device.photoFiles() = photos.walk().filter { it.isFile }.toList()

    /** 最後まで読めた JPEG だけが残っている。 */
    private fun Device.checkPhotos() =
        photoFiles().forEach { file ->
            val bytes = file.readBytes()
            val whole = bytes.take(2) == JPEG_BEGIN && bytes.takeLast(2) == JPEG_END
            assertTrue(whole, "${file.name} is broken (${bytes.size} bytes)")
        }

    suspend fun routeConflict() {
        val points = listOf(waypoint(1, "玄関"), waypoint(2, "キッチン"))
        val route =
            Route(
                first.patrol
                    .load(robot)
                    .getOrThrow()
                    .revision,
                RouteHome("出発点", 0),
                points,
            )
        val actions = first.actions.list(robot).getOrThrow()
        assertEquals(emptyList(), route.problems(actions.actions))
        first.patrol.save(robot, route).getOrThrow()

        val byFirst = first.patrol.load(robot).getOrThrow()
        val bySecond = second.patrol.load(robot).getOrThrow()
        assertEquals(byFirst, bySecond)
        assertTrue(byFirst.sameAs(route))
        first.patrol.save(robot, byFirst.change("e2e-1") { it.copy(name = "げんかん") }).getOrThrow()
        val edited = bySecond.change("e2e-1") { it.copy(name = "後から") }
        assertEquals(RobotError.REVISION_CONFLICT, second.patrol.save(robot, edited).robotError)
        assertEquals(
            "げんかん",
            second.patrol
                .load(robot)
                .getOrThrow()
                .waypoints
                .first()
                .name,
        )
    }

    private suspend fun Device.revision() = patrol.load(robot).getOrThrow().revision

    /** 出発点に置き直し、止まった理由を確認してから始める。 */
    private suspend fun start(
        device: Device,
        leavesAtOnce: Boolean = false,
    ) {
        enterRoom()
        device.acknowledge()
        // behavior は安全状態を遅れて知る。電池の1秒平均も落ち着かせる
        delay(1200)
        val started = device.control.startPatrol(device.revision())
        assertEquals(null, started.robotError, "${device.gateway.status.value}")
        // 巡回中と分かる前に、背面に回る
        if (leavesAtOnce) device.control.finish(stopMode = false)
        device.awaitStatus { it.mode == Mode.PATROL && it.patrol?.index == 1 }
    }

    suspend fun survivesLeaving() {
        start(first, leavesAtOnce = true)
        val runId = first.awaitStatus { it.patrol != null }.patrol!!.runId
        // 別の端末にも、同じ進み具合が届く
        assertEquals(runId, second.awaitStatus { it.mode == Mode.PATROL && it.patrol != null }.patrol!!.runId)
        val route = second.patrol.load(robot).getOrThrow()
        assertEquals(RobotError.INVALID_STATE, second.patrol.save(robot, route.remove("e2e-2")).robotError)
        assertEquals(RobotError.INVALID_STATE, second.history.deleteAll(robot).robotError)

        first.awaitStatus { it.controller == Controller.NONE && it.mode == Mode.PATROL }
        // 異常な切断
        fault("net.drop")
        first.gateway.connection.first { it is ConnectionState.Reconnecting }
        delay(1000)
        assertEquals(runId, first.awaitStatus { it.mode == Mode.PATROL && it.patrol != null }.patrol!!.runId)
        // 切断して、つなぎ直す
        first.gateway.disconnect()
        delay(1000)
        first.connect(robot)
        val again = first.awaitStatus { it.mode == Mode.PATROL && it.patrol != null }
        assertEquals(runId to Controller.NONE, again.patrol!!.runId to again.controller)

        first.control.stopPatrol().getOrThrow()
        first.awaitStatus { it.mode == Mode.IDLE }
        delay(700)
        staysStill(1000)
        assertEquals(RunResult.CANCELLED, latest(runId))
        first.control.finish(stopMode = false)
        first.awaitStatus { it.controller == Controller.NONE }
    }

    /** 記録は、止まった後に書き終わる。 */
    private suspend fun latest(runId: String): RunResult? =
        withTimeout(5000) {
            var run = read(runId)
            while (!run.isFinished) {
                delay(100)
                run = read(runId)
            }
            run.result
        }

    private suspend fun read(runId: String) =
        first.patrol
            .run(robot, runId)
            .getOrThrow()
            .run

    suspend fun emergencyStop() {
        start(first)
        val runId = first.awaitStatus { it.patrol != null }.patrol!!.runId
        delay(1000)
        second.stop()
        first.awaitStatus { it.safety == SafetyState.E_STOP && it.mode == Mode.IDLE }
        delay(500)
        staysStill(1000)
        assertEquals(RunResult.SAFETY_STOP, latest(runId))
        assertEquals(RobotError.SAFETY_NOT_OK, first.control.startPatrol(first.revision()).robotError)
        first.control.release().getOrThrow()
        first.awaitStatus { it.safety != SafetyState.E_STOP }
        first.acknowledge()
        // 解除と確認だけでは、続きを走らない
        staysStill(1500)
        assertEquals(
            Mode.IDLE,
            first.gateway.status.value
                ?.mode,
        )
    }

    suspend fun completes() =
        coroutineScope {
            val begin = TimeSource.Monotonic.markNow()
            val finished =
                async {
                    first.gateway.events
                        .mapNotNull { event -> event.detail.takeIf { event.kind == "patrol.finished" } }
                        .first()
                }
            yield()
            start(first)
            val seen = mutableSetOf<String>()
            val watching =
                launch {
                    first.gateway.status.collect { status ->
                        status?.patrol?.let { seen += if (it.phase == PatrolPhase.RETURNING) "帰り" else it.waypointName }
                    }
                }
            // 進み具合は status で、結果は知らせの id から読み直す
            val runId = withTimeout(PATROL_LIMIT_MS) { finished.await() }
            first.awaitStatus { it.mode == Mode.IDLE }
            watching.cancelAndJoin()
            assertTrue(seen.containsAll(listOf("げんかん", "キッチン", "帰り")), "$seen")
            assertEquals(RunResult.COMPLETED, latest(runId))
            first.history.sync(robot).getOrThrow()
            val cached = first.cached()
            assertNotNull(cached.syncedAtMs)
            assertEquals(
                listOf(RunResult.COMPLETED, RunResult.SAFETY_STOP, RunResult.CANCELLED),
                cached.runs.map { it.details.run.result },
            )
            val run = cached.runs.first()
            assertEquals(runId, run.details.run.id)
            assertEquals(listOf(true, true), run.details.visits.map { it.reached && it.tempC != null })
            assertEquals(2, run.photoIds.size)
            assertTrue(!run.details.lacksVisits(total = 2))
            first.checkPhotos()
            println(
                "  巡回の全体 ${begin.elapsedNow().inWholeSeconds} s、写真 ${first.photoFiles().sumOf { it.length() }} bytes",
            )
        }

    suspend fun interruptedPhotos() =
        coroutineScope {
            val reading = async { second.history.sync(robot) { launch { fault("net.drop") } } }
            // どこで切れても、結果は失敗か、最後まで読めたかのどちらか
            val synced = reading.await()
            println("  途中で切った取り込み ${synced.robotError ?: "完了"}、残った写真 ${second.photoFiles().size} 枚")
            second.checkPhotos()
            // 画面を離れて取り消したときも同じ
            second.stored.removeAll(robot.robotId).getOrThrow()
            val asked = CompletableDeferred<Unit>()
            val leaving = launch { second.history.sync(robot) { asked.complete(Unit) } }
            asked.await()
            leaving.cancelAndJoin()
            assertTrue(second.photoFiles().size < first.photoFiles().size, "取り消す前に終わった")
            second.checkPhotos()
            second.history.sync(robot).getOrThrow()
            second.checkPhotos()
            assertEquals(first.cached().runs, second.cached().runs)
            assertEquals(first.photoFiles().size, second.photoFiles().size)
        }

    suspend fun deletesEverywhere() {
        second.awaitStatus { it.mode == Mode.IDLE }
        first.history.deleteAll(robot).getOrThrow()
        assertEquals(emptyList(), first.cached().runs)
        assertEquals(emptyList(), first.photoFiles())
        // 取り込むまでは、手元に残っている
        assertTrue(
            second
                .cached()
                .runs
                .isNotEmpty(),
        )
        second.history.sync(robot).getOrThrow()
        assertEquals(emptyList(), second.cached().runs)
        assertEquals(emptyList(), second.photoFiles())
    }

    private companion object {
        const val PATROL_LIMIT_MS = 240_000L
        val JPEG_BEGIN = listOf(0xFF.toByte(), 0xD8.toByte())
        val JPEG_END = listOf(0xFF.toByte(), 0xD9.toByte())
    }
}

package com.io.iot.robot.base.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.io.iot.robot.base.data.local.AppDatabase
import com.io.iot.robot.base.data.local.EncryptedTokenStore
import com.io.iot.robot.base.data.local.FolderPhotoFiles
import com.io.iot.robot.base.data.local.RobotPreferences
import com.io.iot.robot.base.data.local.RoomActionDraftStore
import com.io.iot.robot.base.data.local.RoomHistoryStore
import com.io.iot.robot.base.data.local.TokenCipher
import com.io.iot.robot.base.data.remote.ActionHttpApi
import com.io.iot.robot.base.data.remote.Endpoints
import com.io.iot.robot.base.data.remote.KtorControlSocketFactory
import com.io.iot.robot.base.data.remote.KtorVideoSocketFactory
import com.io.iot.robot.base.data.remote.PairingHttpApi
import com.io.iot.robot.base.data.remote.PatrolHttpApi
import com.io.iot.robot.base.data.remote.RobotHttp
import com.io.iot.robot.base.data.remote.SystemHostResolver
import com.io.iot.robot.base.data.remote.WebSocketRobotGateway
import com.io.iot.robot.base.data.remote.createRobotHttpClient
import com.io.iot.robot.base.domain.drive.DriveSessionUseCase
import com.io.iot.robot.base.domain.drive.HeadSessionUseCase
import com.io.iot.robot.base.domain.drive.StickInput
import com.io.iot.robot.base.domain.pairing.HomeAddress
import com.io.iot.robot.base.domain.pairing.PairRobotUseCase
import com.io.iot.robot.base.domain.pairing.UnpairRobotUseCase
import com.io.iot.robot.base.domain.patrol.HistoryUseCase
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.ControlledRequestUseCase
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotStatus
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.UlidRequestIds
import com.io.iot.robot.base.domain.robot.VideoFrame
import com.io.iot.robot.base.domain.robot.robotError
import com.io.iot.robot.base.domain.safety.EmergencyStopUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/** Keystore の代わり。JVM には OS の鍵がない。 */
private object PlainCipher : TokenCipher {
    override suspend fun encrypt(plain: ByteArray) = plain

    override suspend fun decrypt(encrypted: ByteArray) = encrypted
}

/** 1台の端末。アプリと同じ部品を組み立てる。 */
internal class Device(
    parent: CoroutineScope,
    private val name: String,
) {
    private val job = Job(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + job)
    private val folder = createTempDirectory().toFile()
    val photos = File(folder, "photos")
    private val client = createRobotHttpClient()
    private val endpoints = Endpoints(SystemHostResolver(), HomeAddress(allowDevelopment = true))
    private val http = RobotHttp(client, endpoints)
    private val api = PairingHttpApi(http)
    private val start = TimeSource.Monotonic.markNow()
    private val ids = UlidRequestIds()
    private val robots = RobotPreferences(store("settings"))
    private val tokens = EncryptedTokenStore(store("secrets"), PlainCipher)
    val gateway =
        WebSocketRobotGateway(
            KtorControlSocketFactory(client),
            KtorVideoSocketFactory(client),
            endpoints,
            tokens,
            scope,
        ) {
            start.elapsedNow().inWholeMilliseconds
        }
    val control = ControlledRequestUseCase(gateway, ids)
    val stop = EmergencyStopUseCase(gateway, ids, scope)
    val stick = MutableStateFlow(StickInput.CENTER)
    val headStick = MutableStateFlow(StickInput.CENTER)
    private val database =
        Room.databaseBuilder<AppDatabase>(File(folder, "test.db").path).setDriver(BundledSQLiteDriver()).build()
    private val drafts = RoomActionDraftStore(database) { System.currentTimeMillis() }
    val actions = ActionHttpApi(http, tokens)
    val patrol = PatrolHttpApi(http, tokens)
    val stored = RoomHistoryStore(database, FolderPhotoFiles(photos), ids, System::currentTimeMillis)
    val history = HistoryUseCase(patrol, stored)
    private var driving: Job? = null

    /** 映像。操縦の画面を開いているのと同じ。 */
    val frames = mutableListOf<VideoFrame>()
    private var watching: Job? = null

    private fun store(name: String) = PreferenceDataStoreFactory.create { File(folder, "$name.preferences_pb") }

    suspend fun pair(qr: String): Result<PairedRobot> = PairRobotUseCase(api, robots, tokens, name)(qr)

    suspend fun unpair(robot: PairedRobot) = UnpairRobotUseCase(api, robots, tokens, drafts, stored)(robot)

    suspend fun connect(robot: PairedRobot) {
        gateway.connect(robot)
        awaitStatus { true }
    }

    /** 「操縦を始める」。成功してから、走行の指令を送り始める。 */
    suspend fun startDriving() {
        // 人が次のボタンを押すまでの間。behavior は安全状態を最長50 ms遅れて知り、それまでは断る
        delay(200)
        assertTrue(control.startManual().isSuccess, "mode.start: ${gateway.status.value}")
        driving =
            scope.launch {
                launch { HeadSessionUseCase(gateway)(headStick) }
                DriveSessionUseCase(gateway)(stick, maxLinearMps = 0.3)
            }
        awaitStatus { it.mode == Mode.MANUAL }
    }

    suspend fun stopDriving() {
        driving?.cancelAndJoin()
    }

    fun watch() {
        watching = scope.launch { gateway.video.collect { frames += it } }
    }

    suspend fun stopWatching() {
        watching?.cancelAndJoin()
    }

    suspend fun awaitFrames(count: Int) {
        val before = frames.size
        withTimeout(10_000) { while (frames.size < before + count) delay(20) }
    }

    suspend fun awaitStatus(accept: (RobotStatus) -> Boolean): RobotStatus =
        withTimeout(15_000) {
            gateway.connection.first { it is ConnectionState.Connected }
            gateway.status.first { it != null && accept(it) }!!
        }

    /** 「確認しました」。画面に出ている理由だけを送る。原因が残っていれば、押し直す。 */
    suspend fun acknowledge() {
        withTimeout(8_000) {
            while (gateway.status.value?.safety != SafetyState.OK) {
                val shown =
                    gateway.status.value
                        ?.reasons
                        .orEmpty()
                val answer = control.acknowledge(shown)
                assertTrue(answer.robotError in setOf(null, RobotError.REASON_REMAINS), "ack: ${answer.robotError}")
                delay(250)
            }
        }
    }

    suspend fun close() {
        stopDriving()
        gateway.disconnect()
        job.cancel()
        client.close()
        database.close()
        folder.deleteRecursively()
    }
}

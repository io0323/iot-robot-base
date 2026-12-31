package com.io.iot.robot.base.presentation

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.io.iot.robot.base.domain.action.ActionApi
import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionDraft
import com.io.iot.robot.base.domain.action.ActionDraftStore
import com.io.iot.robot.base.domain.action.ActionList
import com.io.iot.robot.base.domain.action.BUILTIN_ACTION_IDS
import com.io.iot.robot.base.domain.action.SavedAction
import com.io.iot.robot.base.domain.drive.DriveCommand
import com.io.iot.robot.base.domain.drive.HeadCommand
import com.io.iot.robot.base.domain.pairing.AccessToken
import com.io.iot.robot.base.domain.pairing.DiscoveredRobot
import com.io.iot.robot.base.domain.pairing.PairedRobotStore
import com.io.iot.robot.base.domain.pairing.PairingApi
import com.io.iot.robot.base.domain.pairing.RobotDiscovery
import com.io.iot.robot.base.domain.pairing.RobotInfo
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.robot.Allow
import com.io.iot.robot.base.domain.robot.BatteryLevel
import com.io.iot.robot.base.domain.robot.ConnectionState
import com.io.iot.robot.base.domain.robot.Controller
import com.io.iot.robot.base.domain.robot.Mode
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.PatrolProgress
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.RobotEvent
import com.io.iot.robot.base.domain.robot.RobotGateway
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.RobotStatus
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.domain.robot.VideoFrame
import com.io.iot.robot.base.domain.robot.robotFailure
import com.io.iot.robot.base.domain.settings.DriveSettingsStore
import com.io.iot.robot.base.presentation.app.AppDependencies
import com.io.iot.robot.base.presentation.app.AppViewModel
import com.io.iot.robot.base.presentation.common.PairingInputs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

internal val robot = PairedRobot("robot-1", "ミマワリ", "192.168.0.5", 8080)

internal fun status(
    mode: Mode = Mode.IDLE,
    safety: SafetyState = SafetyState.OK,
    reasons: Set<StopReason> = emptySet(),
    controller: Controller = Controller.NONE,
    patrol: PatrolProgress? = null,
) = RobotStatus(
    mode = mode,
    safety = safety,
    reasons = reasons,
    allow = (safety == SafetyState.OK).let { Allow(it, it, it, if (it) 0.3 else 0.0) },
    batteryLevel = BatteryLevel.NORMAL,
    batteryVolts = 7.8,
    headPanDeg = 0.0,
    headTiltDeg = 0.0,
    controller = controller,
    patrol = patrol,
    maxLinearMps = 0.3,
)

/** 本体の代わり。要求に応じて、モードと操縦権だけを変える。 */
internal class FakeGateway : RobotGateway {
    override val connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val status = MutableStateFlow<RobotStatus?>(null)
    override val events = MutableSharedFlow<RobotEvent>(extraBufferCapacity = 16)
    val frames = MutableSharedFlow<VideoFrame>(extraBufferCapacity = 16)

    /** 今、映像を受け取っている数。 */
    val watching get() = frames.subscriptionCount.value
    override val video: Flow<VideoFrame> = frames
    val drives = mutableListOf<DriveCommand>()
    val requests = mutableListOf<RobotRequest>()
    var answer: suspend (RobotRequest) -> Result<Unit> = { Result.success(Unit) }

    override suspend fun connect(robot: PairedRobot) {
        if (connection.value == ConnectionState.Disconnected) connection.value = ConnectionState.Connecting
    }

    override suspend fun disconnect() {
        connection.value = ConnectionState.Disconnected
        status.value = null
    }

    override fun drive(command: DriveCommand) {
        drives += command
    }

    override fun head(command: HeadCommand) = Unit

    override suspend fun request(request: RobotRequest): Result<Unit> {
        requests += request
        return answer(request).onSuccess {
            status.value =
                when (request) {
                    is RobotRequest.AcquireControl -> status.value?.copy(controller = Controller.SELF)
                    is RobotRequest.ReleaseControl -> status.value?.copy(controller = Controller.NONE)
                    is RobotRequest.StartMode -> status.value?.copy(mode = request.mode)
                    is RobotRequest.StopMode -> status.value?.copy(mode = Mode.IDLE)
                    else -> status.value
                }
        }
    }
}

internal class FakeStores(
    saved: List<PairedRobot> = listOf(robot),
) : PairedRobotStore,
    TokenStore,
    DriveSettingsStore,
    PairingApi,
    RobotDiscovery {
    override val robots = MutableStateFlow(saved)
    override val damaged = MutableStateFlow(false)
    override val maxLinearMps = MutableStateFlow(0.3)

    /** 端末への保存の結果。 */
    var stored: Result<Unit> = Result.success(Unit)
    val discovered = MutableStateFlow<Result<List<DiscoveredRobot>>?>(null)
    var info: Result<RobotInfo> = Result.success(RobotInfo("robot-1", "ミマワリ", "0.2.0", 1, true))
    var paired: suspend () -> Result<AccessToken> = { Result.success(AccessToken("token")) }
    var unpaired: Result<Unit> = Result.success(Unit)
    var pairCount = 0

    override suspend fun save(robot: PairedRobot) =
        stored.onSuccess { robots.value = robots.value.filterNot { it.robotId == robot.robotId } + robot }

    override suspend fun save(
        robotId: String,
        token: AccessToken,
    ) = Result.success(Unit)

    override suspend fun load(robotId: String) = Result.success(AccessToken("token"))

    override suspend fun remove(robotId: String) =
        stored.onSuccess { robots.value = robots.value.filterNot { it.robotId == robotId } }

    override suspend fun saveMaxLinearMps(value: Double) = stored.onSuccess { maxLinearMps.value = value }

    override suspend fun info(
        host: String,
        port: Int,
    ) = info

    override suspend fun pair(
        host: String,
        port: Int,
        secret: String,
        deviceName: String,
    ): Result<AccessToken> {
        pairCount++
        return paired()
    }

    override suspend fun unpair(
        host: String,
        port: Int,
        token: AccessToken,
    ) = unpaired

    override fun discover(): Flow<Result<List<DiscoveredRobot>>> =
        kotlinx.coroutines.flow.flow {
            discovered.value?.let { emit(it) }
            awaitCancellation()
        }
}

/** 本体のアクションと、端末の下書き。 */
internal class FakeActions :
    ActionApi,
    ActionDraftStore {
    val saved = mutableListOf<ActionDefinition>()

    /** 書かれていないものの版は 1。 */
    val revisions = mutableMapOf<String, Int>()
    var unreadable = 0
    val drafts = MutableStateFlow<Map<String, ActionDraft>>(emptyMap())
    var answer: suspend () -> Result<Unit> = { Result.success(Unit) }
    var stored: Result<Unit> = Result.success(Unit)

    override suspend fun list(robot: PairedRobot): Result<ActionList> =
        answer().map {
            ActionList(
                saved.map { SavedAction(it, revisionOf(it.id), it.id in BUILTIN_ACTION_IDS) },
                unreadable,
            )
        }

    override suspend fun save(
        robot: PairedRobot,
        definition: ActionDefinition,
        revision: Int?,
    ): Result<Unit> {
        val current = saved.firstOrNull { it.id == definition.id }
        return when {
            current == definition -> {
                answer()
            }

            current?.let { revisionOf(it.id) } != revision -> {
                robotFailure(RobotError.REVISION_CONFLICT)
            }

            else -> {
                answer().onSuccess { saveFromAnother(definition) }
            }
        }
    }

    fun saveFromAnother(definition: ActionDefinition) {
        revisions[definition.id] = revisionOf(definition.id) + 1
        saved.removeAll { it.id == definition.id }
        saved += definition
    }

    private fun revisionOf(id: String) = revisions[id] ?: 1

    override suspend fun delete(
        robot: PairedRobot,
        actionId: String,
    ): Result<Unit> = answer().onSuccess { saved.removeAll { it.id == actionId } }

    override fun drafts(robotId: String): Flow<List<ActionDraft>> = drafts.map { it.values.toList() }

    override suspend fun save(
        robotId: String,
        draft: ActionDraft,
    ): Result<Unit> = stored.onSuccess { drafts.value += draft.definition.id to draft }

    override suspend fun remove(
        robotId: String,
        actionId: String,
    ): Result<Unit> = stored.onSuccess { drafts.value -= actionId }

    override suspend fun removeAll(robotId: String): Result<Unit> = stored.onSuccess { drafts.value = emptyMap() }
}

internal fun appViewModel(
    scope: CoroutineScope,
    gateway: FakeGateway = FakeGateway(),
    stores: FakeStores = FakeStores(),
    actions: FakeActions = FakeActions(),
    routes: FakeRoutes = FakeRoutes(),
    history: FakeHistory = FakeHistory(),
): AppViewModel {
    var count = 0
    return AppViewModel(
        AppDependencies(
            gateway = gateway,
            pairingApi = stores,
            robots = stores,
            tokens = stores,
            settings = stores,
            actions = actions,
            drafts = actions,
            route = routes,
            history = history,
            historyStore = history,
            discovery = stores,
            ids = { "id-${++count}" },
            deviceName = "端末",
            version = "0.2.0",
            scope = scope,
        ),
    )
}

internal const val QR = "robot-base://pair?id=robot-1&host=192.168.0.5&port=8080&s=secret"

internal val fakeInputs =
    PairingInputs(scanner = { onText -> TextButton(onClick = { onText(QR) }) { Text("読み取る") } }, paste = null)

package com.io.iot.robot.base.presentation

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.io.iot.robot.base.domain.robot.RobotEvent
import com.io.iot.robot.base.domain.robot.RobotGateway
import com.io.iot.robot.base.domain.robot.RobotRequest
import com.io.iot.robot.base.domain.robot.RobotStatus
import com.io.iot.robot.base.domain.robot.SafetyState
import com.io.iot.robot.base.domain.robot.StopReason
import com.io.iot.robot.base.domain.robot.VideoFrame
import com.io.iot.robot.base.domain.settings.DriveSettingsStore
import com.io.iot.robot.base.presentation.app.AppDependencies
import com.io.iot.robot.base.presentation.app.AppViewModel
import com.io.iot.robot.base.presentation.common.PairingInputs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow

internal val robot = PairedRobot("robot-1", "ミマワリ", "192.168.0.5", 8080)

internal fun status(
    mode: Mode = Mode.IDLE,
    safety: SafetyState = SafetyState.OK,
    reasons: Set<StopReason> = emptySet(),
    controller: Controller = Controller.NONE,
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
    patrol = null,
    maxLinearMps = 0.3,
)

/** 本体の代わり。要求に応じて、モードと操縦権だけを変える。 */
internal class FakeGateway : RobotGateway {
    override val connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val status = MutableStateFlow<RobotStatus?>(null)
    override val events: Flow<RobotEvent> = emptyFlow()
    override val video: Flow<VideoFrame> = emptyFlow()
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
                    is RobotRequest.StartMode -> status.value?.copy(mode = Mode.MANUAL)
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
    override val maxLinearMps = MutableStateFlow(0.3)
    val discovered = MutableStateFlow<Result<List<DiscoveredRobot>>?>(null)
    var info: Result<RobotInfo> = Result.success(RobotInfo("robot-1", "ミマワリ", "0.2.0", 1, true))
    var paired: suspend () -> Result<AccessToken> = { Result.success(AccessToken("token")) }
    var unpaired: Result<Unit> = Result.success(Unit)
    var pairCount = 0

    override suspend fun save(robot: PairedRobot) {
        robots.value = robots.value.filterNot { it.robotId == robot.robotId } + robot
    }

    override suspend fun save(
        robotId: String,
        token: AccessToken,
    ) = Result.success(Unit)

    override suspend fun load(robotId: String) = Result.success(AccessToken("token"))

    override suspend fun remove(robotId: String) {
        robots.value = robots.value.filterNot { it.robotId == robotId }
    }

    override suspend fun saveMaxLinearMps(value: Double) {
        maxLinearMps.value = value
    }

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

internal fun appViewModel(
    scope: CoroutineScope,
    gateway: FakeGateway = FakeGateway(),
    stores: FakeStores = FakeStores(),
): AppViewModel {
    var count = 0
    return AppViewModel(
        AppDependencies(
            gateway = gateway,
            pairingApi = stores,
            robots = stores,
            tokens = stores,
            settings = stores,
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

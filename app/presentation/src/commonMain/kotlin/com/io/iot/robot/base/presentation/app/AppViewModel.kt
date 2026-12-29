package com.io.iot.robot.base.presentation.app

import com.io.iot.robot.base.domain.pairing.PairRobotUseCase
import com.io.iot.robot.base.domain.pairing.PairedRobotStore
import com.io.iot.robot.base.domain.pairing.PairingApi
import com.io.iot.robot.base.domain.pairing.RobotDiscovery
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.pairing.UnpairRobotUseCase
import com.io.iot.robot.base.domain.robot.ControlledRequestUseCase
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RequestIds
import com.io.iot.robot.base.domain.robot.RobotGateway
import com.io.iot.robot.base.domain.safety.EmergencyStopUseCase
import com.io.iot.robot.base.domain.settings.DriveSettingsStore
import com.io.iot.robot.base.presentation.connect.ConnectViewModel
import com.io.iot.robot.base.presentation.drive.DriveViewModel
import com.io.iot.robot.base.presentation.pairing.PairingViewModel
import com.io.iot.robot.base.presentation.settings.SettingsViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class Screen { CONNECT, PAIRING, DRIVE, SETTINGS }

data class AppUiState(
    val screen: Screen = Screen.CONNECT,
    /** 今つないでいる機体。つなぎ直している間も残す。null でない間は、どの画面にも緊急停止を出す。 */
    val robot: PairedRobot? = null,
)

/** 画面が使う部品。実装は、組み立てる側（androidApp）が渡す。 */
class AppDependencies(
    val gateway: RobotGateway,
    val pairingApi: PairingApi,
    val robots: PairedRobotStore,
    val tokens: TokenStore,
    val settings: DriveSettingsStore,
    val discovery: RobotDiscovery,
    val ids: RequestIds,
    val deviceName: String,
    val version: String,
    /** アプリ全体の、1つのスレッドで動く scope。画面を移っても、緊急停止の再送を止めないため。 */
    val scope: CoroutineScope,
)

class AppViewModel(
    dependencies: AppDependencies,
) {
    private val scope = dependencies.scope
    private val gateway = dependencies.gateway
    private val _state = MutableStateFlow(AppUiState())
    val state: StateFlow<AppUiState> = _state.asStateFlow()
    val version = dependencies.version

    val emergencyStop = EmergencyStopUseCase(gateway, dependencies.ids, scope)
    val drive =
        DriveViewModel(
            gateway = gateway,
            requests = ControlledRequestUseCase(gateway, dependencies.ids),
            settings = dependencies.settings,
            ids = dependencies.ids,
            scope = scope,
        )
    val connect =
        ConnectViewModel(
            api = dependencies.pairingApi,
            robots = dependencies.robots,
            discovery = dependencies.discovery,
            scope = scope,
            onOpen = ::open,
            onUnpaired = { openPairing(unpaired = true) },
        )
    val pairing =
        PairingViewModel(
            pair =
                PairRobotUseCase(
                    dependencies.pairingApi,
                    dependencies.robots,
                    dependencies.tokens,
                    dependencies.deviceName,
                ),
            scope = scope,
            // 登録の途中で画面を離れていたら、勝手に開かない
            onPaired = { if (_state.value.screen == Screen.PAIRING) open(it) },
        )
    val settings =
        SettingsViewModel(
            settings = dependencies.settings,
            robots = dependencies.robots,
            unpair = UnpairRobotUseCase(dependencies.pairingApi, dependencies.robots, dependencies.tokens),
            scope = scope,
            beforeRemoving = { if (it.robotId == _state.value.robot?.robotId) disconnect() },
        )

    /** 緊急停止。操縦権の有無にも、ほかの処理にも関係なく、すぐ送る。 */
    fun stopNow() {
        emergencyStop()
        drive.halt()
    }

    fun openPairing(unpaired: Boolean = false) {
        pairing.reset(unpaired)
        _state.update { it.copy(screen = Screen.PAIRING) }
    }

    fun openSettings() {
        _state.update { it.copy(screen = Screen.SETTINGS) }
        scope.launch { drive.end() }
    }

    fun back() {
        when (_state.value.screen) {
            Screen.CONNECT -> {}

            Screen.PAIRING -> {
                _state.update { it.copy(screen = Screen.CONNECT) }
            }

            Screen.SETTINGS -> {
                _state.update { it.copy(screen = if (it.robot == null) Screen.CONNECT else Screen.DRIVE) }
            }

            Screen.DRIVE -> {
                leave()
            }
        }
    }

    /** 背面に回るか、画面が消えた。 */
    fun onBackground() {
        scope.launch { drive.end() }
    }

    private fun open(robot: PairedRobot) {
        _state.value = AppUiState(Screen.DRIVE, robot)
        scope.launch { gateway.connect(robot) }
    }

    private fun leave() {
        scope.launch {
            disconnect()
            _state.update { it.copy(screen = Screen.CONNECT) }
        }
    }

    private suspend fun disconnect() {
        drive.end()
        emergencyStop.cancel()
        gateway.disconnect()
        _state.update { it.copy(robot = null) }
    }
}

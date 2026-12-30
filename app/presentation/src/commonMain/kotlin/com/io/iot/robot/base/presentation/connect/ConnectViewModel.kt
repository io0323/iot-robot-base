package com.io.iot.robot.base.presentation.connect

import com.io.iot.robot.base.domain.pairing.DiscoveredRobot
import com.io.iot.robot.base.domain.pairing.PairedRobotStore
import com.io.iot.robot.base.domain.pairing.PairingApi
import com.io.iot.robot.base.domain.pairing.RobotDiscovery
import com.io.iot.robot.base.domain.robot.PairedRobot
import com.io.iot.robot.base.domain.robot.RobotConstants
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * ローカルネットワークの許可。許可の要らない OS では GRANTED にする。
 *
 * UNKNOWN は、許可の状態を調べられない OS で使う。使わせるが、つながらなければ、許可の設定も案内する。
 */
enum class NetworkAccess { GRANTED, NEEDED, DENIED, UNKNOWN }

data class ConnectUiState(
    val network: NetworkAccess = NetworkAccess.GRANTED,
    val paired: List<PairedRobot> = emptyList(),
    /** 保存した登録の情報が壊れていた。 */
    val damaged: Boolean = false,
    val found: List<DiscoveredRobot> = emptyList(),
    val searching: Boolean = false,
    val notFound: Boolean = false,
    val discoveryError: RobotError? = null,
    val address: String = "",
    val checking: Boolean = false,
    val error: RobotError? = null,
    /** 許可の状態を調べられる OS か。設定画面での名前が違う。 */
    val accessReadable: Boolean = true,
) {
    /** 許可がないせいかもしれないが、断定できない。 */
    val accessDoubtful: Boolean
        get() =
            network == NetworkAccess.UNKNOWN &&
                (notFound || discoveryError != null || error == RobotError.NOT_CONNECTED)
}

class ConnectViewModel(
    private val api: PairingApi,
    private val robots: PairedRobotStore,
    private val discovery: RobotDiscovery,
    private val scope: CoroutineScope,
    private val onOpen: (PairedRobot) -> Unit,
    private val onUnpaired: () -> Unit,
) {
    private val _state = MutableStateFlow(ConnectUiState())
    val state: StateFlow<ConnectUiState> = _state.asStateFlow()
    private var search: Job? = null

    init {
        scope.launch { robots.robots.collect { saved -> _state.update { it.copy(paired = saved) } } }
        scope.launch { robots.damaged.collect { damaged -> _state.update { it.copy(damaged = damaged) } } }
    }

    fun setNetworkAccess(access: NetworkAccess) {
        _state.update {
            it.copy(network = access, accessReadable = it.accessReadable && access != NetworkAccess.UNKNOWN)
        }
    }

    /** 接続画面を出している間だけ探す。 */
    fun startSearch() {
        search?.cancel()
        _state.update { it.copy(searching = true, notFound = false, discoveryError = null, found = emptyList()) }
        search =
            scope.launch {
                launch {
                    delay(NOT_FOUND_AFTER_MS)
                    _state.update { it.copy(notFound = it.found.isEmpty()) }
                }
                discovery.discover().collect { result ->
                    _state.update {
                        it.copy(
                            network =
                                if (result.robotError ==
                                    RobotError.NETWORK_DENIED
                                ) {
                                    NetworkAccess.DENIED
                                } else {
                                    it.network
                                },
                            found = result.getOrDefault(emptyList()),
                            notFound = it.notFound && result.getOrDefault(emptyList()).isEmpty(),
                            discoveryError = result.robotError,
                            searching = result.isSuccess,
                        )
                    }
                }
            }
    }

    fun stopSearch() {
        search?.cancel()
        _state.update { it.copy(searching = false) }
    }

    fun open(robot: PairedRobot) = onOpen(robot)

    fun open(robot: DiscoveredRobot) = check(robot.host, robot.port)

    fun setAddress(address: String) = _state.update { it.copy(address = address, error = null) }

    fun openAddress() {
        val text = _state.value.address.trim()
        val port = text.substringAfter(':', RobotConstants.Protocol.PORT.toString()).toIntOrNull()
        val host = text.substringBefore(':')
        if (host.isEmpty() || port == null || port !in 1..MAX_PORT) {
            _state.update { it.copy(error = RobotError.NOT_CONNECTED) }
        } else {
            check(host, port)
        }
    }

    /** どの機体かを確かめ、登録済みなら開く。 */
    private fun check(
        host: String,
        port: Int,
    ) {
        if (_state.value.checking) {
            return
        }
        _state.update { it.copy(checking = true, error = null) }
        scope.launch {
            val info = api.info(host, port)
            _state.update { it.copy(checking = false, error = info.robotError) }
            val robotId = info.getOrNull()?.robotId ?: return@launch
            val saved = robots.robots.first().firstOrNull { it.robotId == robotId }
            if (saved == null) {
                onUnpaired()
            } else {
                // IP アドレスは変わりうるので、今つながった方を覚える
                val current = saved.copy(host = host, port = port)
                // 覚えられなくても、今回はつなげる。次に開くときに、もう一度探せばよい
                robots.save(current)
                onOpen(current)
            }
        }
    }

    private companion object {
        const val NOT_FOUND_AFTER_MS = 10_000L
        const val MAX_PORT = 65535
    }
}

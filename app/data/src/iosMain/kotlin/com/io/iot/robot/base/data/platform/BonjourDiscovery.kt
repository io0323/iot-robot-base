package com.io.iot.robot.base.data.platform

import com.io.iot.robot.base.domain.pairing.DiscoveredRobot
import com.io.iot.robot.base.domain.pairing.RobotDiscovery
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSData
import platform.Foundation.NSNetService
import platform.Foundation.NSNetServiceDelegateProtocol
import platform.Network.nw_browse_descriptor_create_bonjour_service
import platform.Network.nw_browse_result_copy_endpoint
import platform.Network.nw_browse_result_t
import platform.Network.nw_browser_cancel
import platform.Network.nw_browser_create
import platform.Network.nw_browser_set_browse_results_changed_handler
import platform.Network.nw_browser_set_queue
import platform.Network.nw_browser_set_state_changed_handler
import platform.Network.nw_browser_start
import platform.Network.nw_browser_state_failed
import platform.Network.nw_endpoint_get_bonjour_service_domain
import platform.Network.nw_endpoint_get_bonjour_service_name
import platform.Network.nw_error_domain_dns
import platform.Network.nw_error_get_error_code
import platform.Network.nw_error_get_error_domain
import platform.Network.nw_parameters_create
import platform.darwin.NSObject
import platform.darwin.dispatch_get_main_queue
import platform.darwin.inet_ntop
import platform.posix.AF_INET
import platform.posix.INET_ADDRSTRLEN
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import kotlin.coroutines.resume

private const val SERVICE_TYPE = "_robot-base._tcp"
private const val RESOLVE_TIMEOUT_S = 5.0

/** dns_sd.h の kDNSServiceErr_PolicyDenied。ローカルネットワークの許可がないときに返る。 */
private const val POLICY_DENIED = -65570

private data class Service(
    val name: String,
    val domain: String,
)

private class Change(
    val service: Service,
    val found: Boolean,
)

/** 拒否を示すエラーだけを「許可されていません」とする。ほかの失敗からは、許可の状態は分からない。 */
internal fun discoveryError(
    domain: UInt,
    code: Int,
): RobotError =
    if (domain == nw_error_domain_dns && code == POLICY_DENIED) RobotError.NETWORK_DENIED else RobotError.UNKNOWN

/** mDNS で、同じ Wi-Fi の機体を探す。集めている間だけ動く。 */
@OptIn(ExperimentalForeignApi::class)
class BonjourDiscovery : RobotDiscovery {
    // OS の部品は、画面のスレッドの順番待ちに通知を届ける
    override fun discover(): Flow<Result<List<DiscoveredRobot>>> = search().flowOn(Dispatchers.Main)

    private fun search(): Flow<Result<List<DiscoveredRobot>>> =
        callbackFlow {
            val changes = Channel<Change>(Channel.UNLIMITED)
            val browser =
                nw_browser_create(
                    nw_browse_descriptor_create_bonjour_service(SERVICE_TYPE, domain = null as String?),
                    nw_parameters_create(),
                )
            nw_browser_set_queue(browser, dispatch_get_main_queue())
            nw_browser_set_browse_results_changed_handler(browser) { old, new, _ ->
                val before = old?.service()
                val after = new?.service()
                if (before != null && after == null) changes.trySend(Change(before, found = false))
                if (after != null) changes.trySend(Change(after, found = true))
            }
            nw_browser_set_state_changed_handler(browser) { state, error ->
                val reason =
                    error?.let { discoveryError(nw_error_get_error_domain(it), nw_error_get_error_code(it)) }
                // 拒否されると、失敗ではなく「待っている」になる。ほかの理由で待つ間は、探し続ける
                if (state == nw_browser_state_failed || reason == RobotError.NETWORK_DENIED) {
                    trySend(robotFailure(reason ?: RobotError.UNKNOWN))
                    close()
                }
            }
            launch {
                val found = linkedMapOf<Service, DiscoveredRobot>()
                for (change in changes) {
                    if (change.found) {
                        resolve(change.service)?.let { found[change.service] = it }
                    } else {
                        found -= change.service
                    }
                    send(Result.success(found.values.toList()))
                }
            }
            nw_browser_start(browser)
            awaitClose { nw_browser_cancel(browser) }
        }

    private fun nw_browse_result_t.service(): Service? {
        val endpoint = nw_browse_result_copy_endpoint(this) ?: return null
        val name = nw_endpoint_get_bonjour_service_name(endpoint)?.toKString() ?: return null
        val domain = nw_endpoint_get_bonjour_service_domain(endpoint)?.toKString() ?: return null
        return Service(name, domain)
    }

    private suspend fun resolve(service: Service): DiscoveredRobot? =
        suspendCancellableCoroutine { continuation ->
            val net = NSNetService(domain = service.domain, type = "$SERVICE_TYPE.", name = service.name)
            val answer =
                Answer { address ->
                    net.stop()
                    if (continuation.isActive) {
                        continuation.resume(address?.let { DiscoveredRobot(service.name, it, net.port.toInt()) })
                    }
                }
            net.delegate = answer
            continuation.invokeOnCancellation {
                // delegate は弱い参照なので、終わるまでここで持つ
                answer.stop()
                net.stop()
            }
            net.resolveWithTimeout(RESOLVE_TIMEOUT_S)
        }
}

private class Answer(
    onAnswer: (address: String?) -> Unit,
) : NSObject(),
    NSNetServiceDelegateProtocol {
    private var onAnswer: ((String?) -> Unit)? = onAnswer

    fun stop() {
        onAnswer = null
    }

    override fun netServiceDidResolveAddress(sender: NSNetService) {
        // IPv6 だけが先に分かることがある。本体は IPv4 で待ち受けるので、そろうまで待つ
        val address = sender.addresses.orEmpty().firstNotNullOfOrNull { (it as NSData).ipv4() } ?: return
        onAnswer?.invoke(address)
    }

    override fun netService(
        sender: NSNetService,
        didNotResolve: Map<Any?, *>,
    ) {
        onAnswer?.invoke(null)
    }
}

/** sockaddr の中の、IPv4 のアドレス。 */
@OptIn(ExperimentalForeignApi::class)
private fun NSData.ipv4(): String? {
    val address = bytes?.reinterpret<sockaddr>()?.pointed ?: return null
    if (address.sa_family.toInt() != AF_INET) {
        return null
    }
    return memScoped {
        val text = allocArray<ByteVar>(INET_ADDRSTRLEN)
        val ipv4 = address.ptr.reinterpret<sockaddr_in>().pointed
        inet_ntop(AF_INET, ipv4.sin_addr.ptr, text, INET_ADDRSTRLEN.convert())?.toKString()
    }
}

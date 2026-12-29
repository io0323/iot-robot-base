package com.io.iot.robot.base.data.platform

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.io.iot.robot.base.domain.pairing.DiscoveredRobot
import com.io.iot.robot.base.domain.pairing.RobotDiscovery
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotFailure
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.Inet4Address
import kotlin.coroutines.resume

private sealed interface Change {
    class Found(
        val service: NsdServiceInfo,
    ) : Change

    class Lost(
        val name: String,
    ) : Change
}

/** mDNS で、同じ Wi-Fi の機体を探す。 */
class NsdRobotDiscovery(
    context: Context,
) : RobotDiscovery {
    private val manager = context.getSystemService(NsdManager::class.java)

    override fun discover(): Flow<Result<List<DiscoveredRobot>>> =
        callbackFlow {
            val changes = Channel<Change>(Channel.UNLIMITED)
            val listener =
                object : NsdManager.DiscoveryListener {
                    override fun onServiceFound(service: NsdServiceInfo) {
                        changes.trySend(Change.Found(service))
                    }

                    override fun onServiceLost(service: NsdServiceInfo) {
                        changes.trySend(Change.Lost(service.serviceName))
                    }

                    override fun onStartDiscoveryFailed(
                        serviceType: String,
                        errorCode: Int,
                    ) {
                        trySend(robotFailure(RobotError.UNKNOWN))
                        close()
                    }

                    override fun onStopDiscoveryFailed(
                        serviceType: String,
                        errorCode: Int,
                    ) = Unit

                    override fun onDiscoveryStarted(serviceType: String) = Unit

                    override fun onDiscoveryStopped(serviceType: String) = Unit
                }
            launch {
                val found = linkedMapOf<String, DiscoveredRobot>()
                // 古い Android は、同時に1件しかアドレスを調べられない
                for (change in changes) {
                    when (change) {
                        is Change.Found -> resolve(change.service)?.let { found[it.name] = it }
                        is Change.Lost -> found -= change.name
                    }
                    send(Result.success(found.values.toList()))
                }
            }
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            awaitClose {
                try {
                    manager.stopServiceDiscovery(listener)
                } catch (_: IllegalArgumentException) {
                    // 開始に失敗した後は、登録が残っていない
                }
            }
        }

    // 代わりの API は 34 以上にしかなく、minSdk は 28
    @Suppress("DEPRECATION")
    private suspend fun resolve(service: NsdServiceInfo): DiscoveredRobot? =
        suspendCancellableCoroutine { continuation ->
            manager.resolveService(
                service,
                object : NsdManager.ResolveListener {
                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        val address = (resolved.host as? Inet4Address)?.hostAddress
                        val robot = address?.let { DiscoveredRobot(resolved.serviceName, it, resolved.port) }
                        if (continuation.isActive) continuation.resume(robot)
                    }

                    override fun onResolveFailed(
                        failed: NsdServiceInfo,
                        errorCode: Int,
                    ) {
                        if (continuation.isActive) continuation.resume(null)
                    }
                },
            )
        }

    private companion object {
        const val SERVICE_TYPE = "_robot-base._tcp"
    }
}

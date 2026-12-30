package com.io.iot.robot.base

import com.io.iot.robot.base.data.local.FirstLaunchMarkFile
import com.io.iot.robot.base.data.local.KeychainTokenStore
import com.io.iot.robot.base.data.local.ProtectedPhotoFiles
import com.io.iot.robot.base.data.local.RobotPreferences
import com.io.iot.robot.base.data.local.RoomActionDraftStore
import com.io.iot.robot.base.data.local.RoomHistoryStore
import com.io.iot.robot.base.data.local.SystemKeychain
import com.io.iot.robot.base.data.local.appFolder
import com.io.iot.robot.base.data.local.openAppDatabase
import com.io.iot.robot.base.data.local.openPreferences
import com.io.iot.robot.base.data.platform.BonjourDiscovery
import com.io.iot.robot.base.data.remote.ActionHttpApi
import com.io.iot.robot.base.data.remote.DarwinControlSocketFactory
import com.io.iot.robot.base.data.remote.DarwinVideoSocketFactory
import com.io.iot.robot.base.data.remote.Endpoints
import com.io.iot.robot.base.data.remote.PairingHttpApi
import com.io.iot.robot.base.data.remote.PatrolHttpApi
import com.io.iot.robot.base.data.remote.RobotHttp
import com.io.iot.robot.base.data.remote.SystemHostResolver
import com.io.iot.robot.base.data.remote.WebSocketRobotGateway
import com.io.iot.robot.base.data.remote.continuousTimeMs
import com.io.iot.robot.base.data.remote.createRobotHttpClient
import com.io.iot.robot.base.domain.action.ActionApi
import com.io.iot.robot.base.domain.action.ActionDraftStore
import com.io.iot.robot.base.domain.pairing.HomeAddress
import com.io.iot.robot.base.domain.pairing.PairingApi
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.patrol.HistoryStore
import com.io.iot.robot.base.domain.robot.RequestIds
import com.io.iot.robot.base.domain.robot.RobotGateway
import com.io.iot.robot.base.domain.robot.UlidRequestIds
import com.io.iot.robot.base.presentation.app.AppDependencies
import com.io.iot.robot.base.presentation.app.AppViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.koin.dsl.module
import platform.Foundation.NSBundle
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIDevice

private const val MS_PER_S = 1000

/** 記録の日時にだけ使う。経過時間には使わない。 */
private fun wallClockMs(): Long = (NSDate().timeIntervalSince1970 * MS_PER_S).toLong()

internal val robotModule =
    module {
        // 操縦と通信の状態は、1つのスレッドで扱う前提で作ってある
        single { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
        single { createRobotHttpClient() }
        single { Endpoints(SystemHostResolver(), HomeAddress(ALLOW_DEVELOPMENT_ADDRESS)) }
        single { RobotHttp(get(), get()) }
        single<PairingApi> { PairingHttpApi(get()) }
        single<ActionApi> { ActionHttpApi(get(), get()) }
        single {
            val damaged = MutableStateFlow(false)
            RobotPreferences(openPreferences(appFolder(), "settings.preferences_pb") { damaged.value = true }, damaged)
        }
        single { KeychainTokenStore(SystemKeychain(), FirstLaunchMarkFile(appFolder())) }
        single<TokenStore> { get<KeychainTokenStore>() }
        single { openAppDatabase(appFolder()) }
        single<ActionDraftStore> { RoomActionDraftStore(get(), ::wallClockMs) }
        single<RequestIds> { UlidRequestIds(::wallClockMs) }
        single<HistoryStore> {
            RoomHistoryStore(get(), ProtectedPhotoFiles("${appFolder()}/photos"), get(), ::wallClockMs)
        }
        single { PatrolHttpApi(get(), get()) }
        single<RobotGateway> {
            WebSocketRobotGateway(
                sockets = DarwinControlSocketFactory(),
                videos = DarwinVideoSocketFactory(),
                endpoints = get(),
                tokens = get(),
                scope = get(),
                nowMs = ::continuousTimeMs,
            )
        }
        single {
            val preferences = get<RobotPreferences>()
            AppViewModel(
                AppDependencies(
                    gateway = get(),
                    pairingApi = get(),
                    robots = preferences,
                    tokens = get(),
                    settings = preferences,
                    actions = get(),
                    drafts = get(),
                    route = get<PatrolHttpApi>(),
                    history = get<PatrolHttpApi>(),
                    historyStore = get(),
                    discovery = BonjourDiscovery(),
                    ids = get(),
                    deviceName = UIDevice.currentDevice.name,
                    version = NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as String,
                    scope = get(),
                ),
            )
        }
    }

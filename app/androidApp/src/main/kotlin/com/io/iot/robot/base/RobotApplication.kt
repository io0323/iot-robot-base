package com.io.iot.robot.base

import android.app.Application
import android.os.Build
import android.os.SystemClock
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import com.io.iot.robot.base.data.local.AppDatabase
import com.io.iot.robot.base.data.local.EncryptedTokenStore
import com.io.iot.robot.base.data.local.RobotPreferences
import com.io.iot.robot.base.data.local.RoomActionDraftStore
import com.io.iot.robot.base.data.local.openPreferences
import com.io.iot.robot.base.data.platform.KeystoreTokenCipher
import com.io.iot.robot.base.data.platform.NsdRobotDiscovery
import com.io.iot.robot.base.data.remote.ActionHttpApi
import com.io.iot.robot.base.data.remote.Endpoints
import com.io.iot.robot.base.data.remote.KtorControlSocketFactory
import com.io.iot.robot.base.data.remote.PairingHttpApi
import com.io.iot.robot.base.data.remote.RobotHttp
import com.io.iot.robot.base.data.remote.SystemHostResolver
import com.io.iot.robot.base.data.remote.WebSocketRobotGateway
import com.io.iot.robot.base.data.remote.createRobotHttpClient
import com.io.iot.robot.base.domain.action.ActionApi
import com.io.iot.robot.base.domain.action.ActionDraftStore
import com.io.iot.robot.base.domain.pairing.HomeAddress
import com.io.iot.robot.base.domain.pairing.PairingApi
import com.io.iot.robot.base.domain.pairing.TokenStore
import com.io.iot.robot.base.domain.robot.RobotGateway
import com.io.iot.robot.base.domain.robot.UlidRequestIds
import com.io.iot.robot.base.presentation.app.AppDependencies
import com.io.iot.robot.base.presentation.app.AppViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.dsl.module
import java.io.File

class RobotApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        startKoin {
            androidContext(this@RobotApplication)
            modules(robotModule)
        }
    }
}

private val robotModule =
    module {
        // 操縦と通信の状態は、1つのスレッドで扱う前提で作ってある
        single { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
        single { createRobotHttpClient() }
        single { Endpoints(SystemHostResolver(), HomeAddress(ALLOW_DEVELOPMENT_ADDRESS)) }
        single { RobotHttp(get(), get()) }
        single<PairingApi> { PairingHttpApi(get()) }
        single<ActionApi> { ActionHttpApi(get(), get()) }
        single {
            val file = File(androidContext().filesDir, "settings.preferences_pb")
            val damaged = MutableStateFlow(false)
            RobotPreferences(openPreferences(file) { damaged.value = true }, damaged)
        }
        single<TokenStore> {
            // バックアップの対象にならない場所に置く
            val file = File(androidContext().noBackupFilesDir, "tokens.preferences_pb")
            EncryptedTokenStore(openPreferences(file), KeystoreTokenCipher())
        }
        single<ActionDraftStore> {
            val database =
                Room
                    .databaseBuilder<AppDatabase>(androidContext(), "robot-base.db")
                    .setDriver(AndroidSQLiteDriver())
                    .setQueryCoroutineContext(Dispatchers.IO)
                    .build()
            RoomActionDraftStore(database, System::currentTimeMillis)
        }
        single<RobotGateway> {
            WebSocketRobotGateway(KtorControlSocketFactory(get()), get(), get(), get(), SystemClock::elapsedRealtime)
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
                    discovery = NsdRobotDiscovery(androidContext()),
                    ids = UlidRequestIds(System::currentTimeMillis),
                    deviceName = Build.MODEL,
                    version = BuildConfig.VERSION_NAME,
                    scope = get(),
                ),
            )
        }
    }

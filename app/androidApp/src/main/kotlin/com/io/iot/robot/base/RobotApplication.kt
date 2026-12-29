package com.io.iot.robot.base

import android.app.Application
import android.os.Build
import android.os.SystemClock
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.io.iot.robot.base.data.local.EncryptedTokenStore
import com.io.iot.robot.base.data.local.RobotPreferences
import com.io.iot.robot.base.data.platform.KeystoreTokenCipher
import com.io.iot.robot.base.data.platform.NsdRobotDiscovery
import com.io.iot.robot.base.data.remote.Endpoints
import com.io.iot.robot.base.data.remote.KtorControlSocketFactory
import com.io.iot.robot.base.data.remote.PairingHttpApi
import com.io.iot.robot.base.data.remote.SystemHostResolver
import com.io.iot.robot.base.data.remote.WebSocketRobotGateway
import com.io.iot.robot.base.data.remote.createRobotHttpClient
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
        single<PairingApi> { PairingHttpApi(get(), get()) }
        single {
            val file = File(androidContext().filesDir, "settings.preferences_pb")
            RobotPreferences(PreferenceDataStoreFactory.create { file })
        }
        single<TokenStore> {
            // バックアップの対象にならない場所に置く
            val file = File(androidContext().noBackupFilesDir, "tokens.preferences_pb")
            EncryptedTokenStore(PreferenceDataStoreFactory.create { file }, KeystoreTokenCipher())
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
                    discovery = NsdRobotDiscovery(androidContext()),
                    ids = UlidRequestIds(System::currentTimeMillis),
                    deviceName = Build.MODEL,
                    version = BuildConfig.VERSION_NAME,
                    scope = get(),
                ),
            )
        }
    }

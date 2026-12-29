plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    android {
        namespace = "com.io.iot.robot.base.data"
        compileSdk {
            version =
                release(
                    libs.versions.android.compileSdk
                        .get()
                        .toInt(),
                ) {
                    minorApiLevel =
                        libs.versions.android.compileSdkMinor
                            .get()
                            .toInt()
                }
        }
        minSdk =
            libs.versions.android.minSdk
                .get()
                .toInt()
        withHostTest {}
    }
    // 端末やエミュレーターなしで試験するための対象。配るものには含まない
    jvm()
    iosArm64()
    iosSimulatorArm64()

    applyDefaultHierarchyTemplate()

    sourceSets {
        commonMain.dependencies {
            implementation(project(":domain"))
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.androidx.datastore.preferences)
            api(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        // Android と、試験用の JVM で同じ通信の部品を使う
        val jvmSharedMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                implementation(libs.ktor.client.okhttp)
            }
        }
        androidMain.get().dependsOn(jvmSharedMain)
        jvmMain.get().dependsOn(jvmSharedMain)
        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }
    }
}

// シミュレーターが要る試験は、make app-e2e からだけ動かす
val e2e = providers.gradleProperty("e2e").isPresent
tasks.named<Test>("jvmTest") {
    filter {
        if (e2e) includeTestsMatching("*E2eTest") else excludeTestsMatching("*E2eTest")
    }
    if (e2e) {
        outputs.upToDateWhen { false }
        testLogging {
            events("passed", "failed")
            showStandardStreams = true
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
}

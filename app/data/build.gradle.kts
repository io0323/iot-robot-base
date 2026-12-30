plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.ksp)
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
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        // OS の SQLite を使う
        target.binaries.all { linkerOpts("-lsqlite3") }
        target.compilations
            .getByName("main")
            .cinterops
            .create("websocket")
    }

    applyDefaultHierarchyTemplate()

    sourceSets {
        commonMain.dependencies {
            implementation(project(":domain"))
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.androidx.datastore.preferences)
            api(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
            api(libs.androidx.room.runtime)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.network)
        }
        jvmTest.dependencies {
            implementation(libs.androidx.sqlite.bundled)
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
        val jvmSharedTest by creating { dependsOn(commonTest.get()) }
        named("androidHostTest") { dependsOn(jvmSharedTest) }
        jvmTest.get().dependsOn(jvmSharedTest)
        // 保存の試験。端末の外の Android では、データベースの部品が動かないので分ける
        val storageTest by creating { dependsOn(commonTest.get()) }
        jvmTest.get().dependsOn(storageTest)
        iosTest.get().dependsOn(storageTest)
        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
            implementation(libs.androidx.sqlite.framework)
        }
    }
}

dependencies {
    listOf(
        "kspAndroid",
        "kspJvm",
        "kspIosArm64",
        "kspIosSimulatorArm64",
    ).forEach { add(it, libs.androidx.room.compiler) }
}

ksp {
    // 版を上げるときに、前の形と比べるため
    arg("room.schemaLocation", "$projectDir/schemas")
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

tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest>().configureEach {
    // SIMCTL_CHILD_ で始まるものだけが、シミュレーターの中へ届く
    environment("SIMCTL_CHILD_ROBOT_BASE_MODULE_FOLDER", layout.projectDirectory.asFile.path)
    // CI のシミュレーターでだけ起きる不合格の、理由を残す
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
}

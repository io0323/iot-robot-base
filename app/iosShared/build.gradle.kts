plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
}

// Xcode のビルドの種類。開発用の部品を、公開用のフレームワークに入れないため
val released = providers.environmentVariable("CONFIGURATION").orNull == "Release"

kotlin {
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "RobotBaseShared"
            isStatic = true
            binaryOption("bundleId", "com.io.iot.robot.base.shared")
        }
    }

    sourceSets {
        iosMain {
            kotlin.srcDir(if (released) "src/release" else "src/debug")
            dependencies {
                // 組み立てる側だけが、すべての層を知る
                implementation(project(":domain"))
                implementation(project(":data"))
                implementation(project(":presentation"))
                implementation(libs.compose.runtime)
                implementation(libs.compose.ui)
                implementation(libs.compose.foundation)
                implementation(libs.compose.material3)
                implementation(libs.compose.resources)
                implementation(libs.androidx.datastore.preferences)
                implementation(libs.koin.core)
            }
        }
    }
}

compose.resources {
    packageOfResClass = "com.io.iot.robot.base.shared.resources"
    generateResClass = always
}

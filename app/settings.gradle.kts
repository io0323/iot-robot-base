rootProject.name = "robot-base-app"

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google()
        mavenCentral()
    }
}

include(":domain", ":data", ":presentation", ":androidApp", ":iosShared")

// 使っている部品やビルドの道具が、脆弱性のある版を求めるもの。直した版に上げる（OQ-37）。
// 求める側が新しい版になったら消す
val patched =
    mapOf(
        "com.google.guava:guava" to "33.7.2",
        "org.bitbucket.b_c:jose4j" to "0.9.7",
        "org.bouncycastle:bcpkix-jdk18on" to "1.87",
        "org.bouncycastle:bcprov-jdk18on" to "1.87",
        "org.bouncycastle:bcutil-jdk18on" to "1.87",
        "org.freemarker:freemarker" to "2.3.35",
        "org.jdom:jdom2" to "2.0.6.1",
    )

fun Configuration.usePatched() =
    resolutionStrategy.eachDependency {
        val version = patched[requested.module.toString()] ?: return@eachDependency
        // guava は、Android 用と JVM 用で版の名前が違う
        val flavor = requested.version.orEmpty().substringAfter('-', "")
        useVersion(if (requested.name == "guava") "$version-${flavor.ifEmpty { "android" }}" else version)
    }

gradle.beforeProject {
    buildscript.configurations.configureEach { usePatched() }
    configurations.configureEach { usePatched() }
}

import org.gradle.api.artifacts.result.UnresolvedDependencyResult

plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.kover) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.ktlint)
}

allprojects {
    apply(plugin = "org.jlleitschuh.gradle.ktlint")
    extensions.configure<org.jlleitschuh.gradle.ktlint.KtlintExtension> {
        version.set(rootProject.libs.versions.ktlint)
        filter {
            // 文字列リソースから作られるコードは、書式の対象にしない
            exclude { it.file.path.contains("/build/generated/") }
        }
    }
}

// 脆弱性とライセンスの検査に渡す、間接の依存とビルドの道具も含めた一覧。1行に「区分 group:name:version」を書く
val listDependencies by tasks.registering {
    val output = layout.buildDirectory.file("dependencies.txt")
    outputs.file(output)
    outputs.upToDateWhen { false }
    notCompatibleWithConfigurationCache("構成をその場で解決する")
    doLast {
        val missing = mutableSetOf<String>()

        fun modules(configuration: Configuration): List<String> {
            val result = configuration.incoming.resolutionResult
            result.allDependencies
                .filterIsInstance<UnresolvedDependencyResult>()
                .mapNotNullTo(missing) { (it.attempted as? ModuleComponentSelector)?.run { "$group:$module:" } }
            return result.allComponents
                .mapNotNull { it.id as? ModuleComponentIdentifier }
                .map { "${it.group}:${it.module}:${it.version}" }
        }

        val lines = sortedSetOf<String>()
        allprojects.forEach { project ->
            modules(project.buildscript.configurations.getByName("classpath")).mapTo(lines) { "build $it" }
            project.configurations.filter { it.isCanBeResolved }.forEach { configuration ->
                // 配るアプリに入るものを、試験とビルドだけのものと分ける
                val shipped = configuration.name in setOf("releaseRuntimeClasspath", "iosArm64CompileKlibraries")
                modules(configuration).mapTo(lines) { "${if (shipped) "app" else "build"} $it" }
            }
        }
        // どの構成でも解決できなかったものを飛ばすと、調べていない部品が残る
        val unknown = missing.filter { module -> lines.none { it.substringAfter(" ").startsWith(module) } }
        check(unknown.isEmpty()) { "解決できない依存：$unknown" }
        output
            .get()
            .asFile
            .apply { parentFile.mkdirs() }
            .writeText(lines.joinToString("\n", postfix = "\n"))
    }
}

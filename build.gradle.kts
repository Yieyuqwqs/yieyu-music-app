plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.parcelize) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
    // 覆盖率聚合在根项目：各模块各自 apply 同一插件（见各 build.gradle.kts），
    // 根项目用 kover(project(...)) 把全部模块并成一份总报告。
    alias(libs.plugins.kover)
}

// 覆盖率总报告包含全部模块（含 app/ui/mvi 的新单测）。不设 verify 硬门槛：
// 先看 CI 首跑的真实数字，再决定防倒退下限，避免拍脑袋的门槛挂 CI。
dependencies {
    kover(project(":app"))
    kover(project(":core:domain"))
    kover(project(":core:mvi"))
    kover(project(":core:network"))
    kover(project(":core:native"))
    kover(project(":core:ui"))
    kover(project(":core:player"))
    kover(project(":core:customsource"))
    kover(project(":feature:search"))
    kover(project(":feature:player"))
}

kover {
    reports {
        filters {
            excludes {
                // 生成代码不进分母：Hilt 工厂/注入器、BuildConfig、序列化生成类；它们永远不会被单测直接覆盖，
                // 算进去只会把数字灌水。
                classes(
                    "*.BuildConfig",
                    "*_HiltModules*",
                    "Hilt_*",
                    "*_Factory",
                    "*_MembersInjector",
                    "*\$\$serializer",
                    "io.github.proify.lyricon.*",
                )
            }
        }
    }
}

// JVM 单测无 .so：敏感常量密钥半边以系统属性注入测试进程（不进 APK）。
val testKeyShareHex: String = run {
    val commit = System.getenv("OBFUSCATION_COMMIT") ?: System.getenv("GITHUB_SHA")
        ?: ProcessBuilder("git", "rev-parse", "HEAD").directory(rootProject.projectDir)
            .start().inputStream.bufferedReader().readText().trim().ifBlank { "local" }
    val process = ProcessBuilder(
        "python3", rootProject.file("scripts/obfuscation.py").absolutePath, "share-hex",
    ).directory(rootProject.projectDir).apply {
        environment()["OBFUSCATION_SEED"] = System.getenv("OBFUSCATION_SEED") ?: ""
        environment()["OBFUSCATION_COMMIT"] = commit
    }.start()
    process.inputStream.bufferedReader().readText().trim()
}
subprojects {
    tasks.withType<Test>().configureEach {
        systemProperty("yieyu.keyshare.hex", testKeyShareHex)
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.androidx.baselineprofile) apply false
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

// 覆盖率总报告包含全部模块（含 app/ui 的新单测）。不设 verify 硬门槛：
// 先看 CI 首跑的真实数字，再决定防倒退下限，避免拍脑袋的门槛挂 CI。
dependencies {
    kover(project(":app"))
    kover(project(":core:domain"))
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

// JVM 单测无 .so：解密桩（含全密钥与算法）只进各模块 test 源集，
// 永不进 APK；SensitiveStrings 经系统属性反射取桩类，真机无此属性。
val testUnsealerSeed: String = System.getenv("OBFUSCATION_SEED") ?: ""
val testUnsealerCommit: String =
    System.getenv("OBFUSCATION_COMMIT") ?: System.getenv("GITHUB_SHA")
        ?: ProcessBuilder("git", "rev-parse", "HEAD").directory(rootProject.projectDir)
            .start().inputStream.bufferedReader().readText().trim()
            .ifBlank { "local" }
val testUnsealerGenDir = layout.buildDirectory.dir("generated/obfuscation/test-stub")
val generateTestUnsealer by tasks.registering(Exec::class) {
    inputs.property("seed", testUnsealerSeed)
    inputs.property("commit", testUnsealerCommit)
    inputs.file(rootProject.file("scripts/obfuscation.py"))
    outputs.dir(testUnsealerGenDir)
    environment("OBFUSCATION_SEED", testUnsealerSeed)
    environment("OBFUSCATION_COMMIT", testUnsealerCommit)
    commandLine(
        "python3", rootProject.file("scripts/obfuscation.py").absolutePath,
        "test-stub", testUnsealerGenDir.get().asFile.absolutePath,
    )
}
subprojects {
    // 新库带 Kotlin 2.4 元数据，Hilt 2.58 自带读取器只认到 2.3：全配置强制新读取器
    configurations.configureEach {
        resolutionStrategy { force("org.jetbrains.kotlin:kotlin-metadata-jvm:2.4.21") }
    }
    tasks.withType<Test>().configureEach {
        systemProperty(
            "yieyu.test.unsealer",
            "com.yieyu.core.domain.util.TestUnsealer",
        )
    }
    tasks.matching {
        (it.name.startsWith("compile") || it.name.startsWith("ksp")) &&
            it.name.contains("Test")
    }.configureEach { dependsOn(generateTestUnsealer) }
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
            sourceSets.named("test") { kotlin.srcDir(testUnsealerGenDir) }
        }
    }
    plugins.withId("com.android.library") {
        extensions.configure<com.android.build.api.dsl.LibraryExtension> {
            sourceSets.getByName("test") { java.srcDir(testUnsealerGenDir) }
        }
    }
    plugins.withId("com.android.application") {
        extensions.configure<com.android.build.api.dsl.ApplicationExtension> {
            sourceSets.getByName("test") { java.srcDir(testUnsealerGenDir) }
        }
    }
}

plugins {
    alias(libs.plugins.kover)
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(libs.javax.inject)
    // LibraryRepository 暴露 StateFlow。kotlinx-coroutines-core 是纯 Kotlin，
    // 不引入任何 Android 依赖，域层的「零 Android」约束不破。
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
}

// 敏感常量密文注册表生成（混淆漂移 B）：种子=CI secret+commit，每包密文不同。
val obfuscationSeed: String = System.getenv("OBFUSCATION_SEED") ?: ""
val obfuscationCommit: String =
    System.getenv("OBFUSCATION_COMMIT") ?: System.getenv("GITHUB_SHA")
        ?: ProcessBuilder("git", "rev-parse", "HEAD").directory(rootProject.projectDir)
            .start().inputStream.bufferedReader().readText().trim()
            .ifBlank { "local" }
val sensitiveGenDir = layout.buildDirectory.dir("generated/obfuscation/main")
val nativeShareGenDir = layout.buildDirectory.dir("generated/obfuscation/native-share")

val generateSensitiveStrings by tasks.registering(Exec::class) {
    inputs.property("seed", obfuscationSeed)
    inputs.property("commit", obfuscationCommit)
    inputs.file(rootProject.file("scripts/sensitive_strings.json"))
    inputs.file(rootProject.file("scripts/obfuscation.py"))
    outputs.dir(sensitiveGenDir)
    outputs.dir(nativeShareGenDir)
    environment("OBFUSCATION_SEED", obfuscationSeed)
    environment("OBFUSCATION_COMMIT", obfuscationCommit)
    commandLine(
        "python3", rootProject.file("scripts/obfuscation.py").absolutePath,
        "sensitive", sensitiveGenDir.get().asFile.absolutePath,
    )
    doLast {
        exec {
            environment("OBFUSCATION_SEED", obfuscationSeed)
            environment("OBFUSCATION_COMMIT", obfuscationCommit)
            commandLine(
                "python3", rootProject.file("scripts/obfuscation.py").absolutePath,
                "native-share", nativeShareGenDir.get().asFile.absolutePath,
            )
        }
    }
}

kotlin {
    sourceSets {
        main {
            kotlin.srcDir(sensitiveGenDir)
        }
        test {
            // JVM 单测桩：NativeSecurity.keyShare 的测试替身，不进 APK
            kotlin.srcDir(nativeShareGenDir.map { it.dir("test-stub") })
        }
    }
}

tasks.named("compileKotlin") { dependsOn(generateSensitiveStrings) }
tasks.named("compileTestKotlin") { dependsOn(generateSensitiveStrings) }

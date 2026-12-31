plugins {
    alias(libs.plugins.kover)
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.yieyu.core.nativebridge"
    compileSdk = 37
    compileSdkMinor = 0

    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("proguard-rules.pro")
        minSdk = 24
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared")
                cppFlags += listOf("-std=c++17", "-fexceptions", "-frtti")
            }
        }
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

    lint {
        disable += "UnsafeOptInUsageError"
    }
}

dependencies {
    // 纯 JVM 单测：频谱抽头的"逐字节透传"必须能离线验证，不能靠真机听
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    implementation(project(":core:domain"))
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.media3.common)
}

// 全密钥分片头生成：只进 .so，debug/release 同一解密入口。
val obfuscationSeed: String = System.getenv("OBFUSCATION_SEED") ?: ""
val obfuscationCommit: String =
    System.getenv("OBFUSCATION_COMMIT") ?: System.getenv("GITHUB_SHA")
        ?: ProcessBuilder("git", "rev-parse", "HEAD").directory(rootProject.projectDir)
            .start().inputStream.bufferedReader().readText().trim()
            .ifBlank { "local" }
val nativeKeyGenDir = layout.buildDirectory.dir("generated/obfuscation/native-key")

val generateNativeKey by tasks.registering(Exec::class) {
    inputs.property("seed", obfuscationSeed)
    inputs.property("commit", obfuscationCommit)
    inputs.file(rootProject.file("scripts/obfuscation.py"))
    outputs.dir(nativeKeyGenDir)
    environment("OBFUSCATION_SEED", obfuscationSeed)
    environment("OBFUSCATION_COMMIT", obfuscationCommit)
    commandLine(
        "python3", rootProject.file("scripts/obfuscation.py").absolutePath,
        "native-key", nativeKeyGenDir.get().asFile.absolutePath,
    )
}

android {
    defaultConfig {
        externalNativeBuild {
            cmake {
                arguments += "-DYIEYU_GENERATED_DIR=" +
                    nativeKeyGenDir.get().asFile.absolutePath
            }
        }
    }
}

tasks.matching { it.name.startsWith("externalNativeBuild") || it.name.startsWith("configureCMake") ||
        it.name.startsWith("buildCMake") || it.name.startsWith("compile") || it.name.startsWith("ksp") }
    .configureEach { dependsOn(generateNativeKey) }

// JNI 动态注册表生成（RegisterNatives）：类名不进 .so，bridge 类可自由改名。
val jniGenDir = layout.buildDirectory.dir("generated/obfuscation/jni")
val generateJniRegister by tasks.registering(Exec::class) {
    inputs.dir("src/main/java/com/yieyu/core/nativebridge")
    inputs.file(rootProject.file("scripts/gen_jni_register.py"))
    outputs.dir(jniGenDir)
    commandLine(
        "python3", rootProject.file("scripts/gen_jni_register.py").absolutePath,
        jniGenDir.get().asFile.absolutePath,
    )
}
android {
    sourceSets {
        getByName("main") {
            java.srcDir(jniGenDir)
        }
    }
    defaultConfig {
        externalNativeBuild {
            cmake {
                arguments += "-DYIEYU_JNI_GEN_DIR=" +
                    jniGenDir.get().asFile.absolutePath
            }
        }
    }
}
tasks.matching {
    it.name.startsWith("externalNativeBuild") || it.name.startsWith("configureCMake") ||
        it.name.startsWith("buildCMake") || it.name.startsWith("compile") ||
        it.name.startsWith("ksp") || it.name.contains("lint", ignoreCase = true)
}.configureEach { dependsOn(generateJniRegister) }

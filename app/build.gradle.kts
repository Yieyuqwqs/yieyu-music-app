import com.android.build.api.variant.FilterConfiguration

plugins {
    alias(libs.plugins.kover)
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    // Lyricon vendoring 协议模型用 @Parcelize / @Serializable
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    alias(libs.plugins.androidx.baselineprofile)
}

// ---- 发布签名与版本（防泄露口径，见 RELEASE.md「防泄露硬化」） ---- keystore 永不进仓库：
// CI 用 secrets.KEYSTORE_BASE64 还原成文件后。
fun releaseProp(name: String): String? =
    (findProperty(name) as String?)?.takeIf { it.isNotBlank() }
        ?: System.getenv(name)?.takeIf { it.isNotBlank() }

val ksFile: String? = releaseProp("KEYSTORE_FILE")
val ksPassword: String? = releaseProp("KEYSTORE_PASSWORD")
val ksAlias: String? = releaseProp("KEY_ALIAS")
val ksKeyPassword: String? = releaseProp("KEY_PASSWORD")
val hasReleaseSigning = listOf(ksFile, ksPassword, ksAlias, ksKeyPassword)
    .all { it != null } && file(ksFile!!).exists()
if (!hasReleaseSigning) {
    println(
        "[yieyu] 警告：未配置正式签名（KEYSTORE_FILE 等环境变量），" +
            "release 将使用 debug 签名，仅供自测、不可分发。",
    )
}

// 版本规范：正式版 versionName = 0.0.0.1（四段式，
// 与 git tag v0.0.0.1 对齐）。
val appVersionCode: Int = releaseProp("VERSION_CODE")?.toIntOrNull() ?: 2
val appVersionName: String = releaseProp("VERSION_NAME") ?: "0.0.0.1"

// ABI 分包的 versionCode 偏移：成品码 = appVersionCode * 10 + 偏移（
// universal 无 ABI 过滤器、偏移 0）。
val abiVersionOffsets: Map<String, Int> = mapOf(
    "armeabi-v7a" to 1,
    "arm64-v8a" to 2,
    "x86_64" to 3,
)

// TamperCheck 的预期签名指纹（SHA-256，逗号分隔可多值，轮换期并存）；
// 未注入 = 不判签名（正式 keystore 就绪后由 CI secrets 注入，见 RELEASE.md）
val expectedCertSha256: String = releaseProp("EXPECTED_CERT_SHA256") ?: ""
// 指纹已注入却没有正式签名 = 出来的 release 包必然签名不符、
// TamperCheck 判 compromised 摘凭据头（登录直连全灭）。
if (expectedCertSha256.isNotBlank() && !hasReleaseSigning) {
    throw GradleException(
        "EXPECTED_CERT_SHA256 已注入但未配置正式签名（KEYSTORE_FILE 等）：" +
            "此包签名必然与预期指纹不符、防篡改会摘凭据头。" +
            "请同时配置 KEYSTORE_BASE64/KEYSTORE_PASSWORD/KEY_ALIAS/KEY_PASSWORD，" +
            "或清空 EXPECTED_CERT_SHA256 走未判定路径。",
    )
}

// 混淆字典漂移（A）：种子=CI secret+commit，每包类名映射全不同，同种子可复现。
val obfuscationSeed: String = System.getenv("OBFUSCATION_SEED") ?: ""
val obfuscationCommit: String =
    System.getenv("OBFUSCATION_COMMIT") ?: System.getenv("GITHUB_SHA")
        ?: ProcessBuilder("git", "rev-parse", "HEAD").directory(rootProject.projectDir)
            .start().inputStream.bufferedReader().readText().trim()
            .ifBlank { "local" }
// 构建身份进包：软件内更新按 CI 编号比新旧（versionName 恒定比不出），本地包编号 0
val ciRunNumber: Int = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
val obfuscationGenDir = layout.buildDirectory.dir("generated/obfuscation")
val generateObfuscationRules by tasks.registering(Exec::class) {
    inputs.property("seed", obfuscationSeed)
    inputs.property("commit", obfuscationCommit)
    inputs.file(rootProject.file("scripts/obfuscation.py"))
    outputs.dir(obfuscationGenDir)
    environment("OBFUSCATION_SEED", obfuscationSeed)
    environment("OBFUSCATION_COMMIT", obfuscationCommit)
    commandLine(
        "python3", rootProject.file("scripts/obfuscation.py").absolutePath,
        "dict", obfuscationGenDir.get().asFile.absolutePath,
    )
}
tasks.matching { it.name == "minifyReleaseWithR8" || it.name.contains("lint", ignoreCase = true) }
    .configureEach { dependsOn(generateObfuscationRules) }

android {
    namespace = "com.yieyu.music"
    compileSdk = 37
    compileSdkMinor = 0

    defaultConfig {
        applicationId = "com.yieyu.musicplayer"
        minSdk = 24
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "EXPECTED_CERT_SHA256", "\"$expectedCertSha256\"")
        buildConfigField("String", "BUILD_COMMIT", "\"$obfuscationCommit\"")
        buildConfigField("int", "CI_RUN_NUMBER", "$ciRunNumber")
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(ksFile!!)
                storePassword = ksPassword
                keyAlias = ksAlias
                keyPassword = ksKeyPassword
            }
        }
    }

    buildTypes {
        release {
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                // 无正式密钥时 debug 兜底（构建日志已警告）：保证 CI/本地
                // 永远出得了包验证 R8，但此包不可分发
                signingConfigs.getByName("debug")
            }
            // R8：混淆 + 代码裁剪 + 资源压缩（规则见 proguard-rules.pro）
            isMinifyEnabled = true
            isShrinkResources = true
            // 不用默认 proguard-android-optimize.txt：它整包 keep native 类名，
            // 与 RegisterNatives 动态绑定冲突；需要的默认项已逐项写进 proguard-rules.pro。
            proguardFiles(
                "proguard-rules.pro",
                obfuscationGenDir.get().file("rules.pro").asFile,
            )
        }
    }

    buildFeatures { compose = true; aidl = true; buildConfig = true }

    // ABI 分包（夜雨拍板）：universal 包里三套 .so 占 27MB、单机只用一套，
    // arm64 单包约 21MB（估算，CI 实包为准）。
    splits {
        abi {
            isEnable = true
            reset()
            // 漂移验证第二包只比 arm64（audit compare 只看 arm64），
            // 只出 arm64 单包省掉其余 ABI 的打包/R8 后处理；正式出包不带此属性、四包照旧。
            if (project.hasProperty("driftArm64Only")) {
                include("arm64-v8a")
                isUniversalApk = false
            } else {
                include("arm64-v8a", "armeabi-v7a", "x86_64")
                isUniversalApk = true
            }
        }
    }

    // .so 不解压、直接 mmap 加载：配合 native 的 16KB 页对齐，
    // 也减小安装占用（minSdk 24 已支持 extractNativeLibs=false）
    packaging {
        jniLibs {
            useLegacyPackaging = false
            // ONNX Runtime 只用 C API（dlopen libonnxruntime.so）：
            // Java/JNI 胶水库不用；x86 不在分包 ABI 内，universal 包也不带
            excludes += listOf(
                "**/libonnxruntime4j_jni.so",
                "lib/x86/**",
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
}

// 每个 ABI 成品包写自己的 versionCode（偏移口径见 abiVersionOffsets）：
// 不写则四包同码，商店/安装器分不清、跨包覆盖也判不出新旧。
androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val abi = output.filters
                .singleOrNull { it.filterType == FilterConfiguration.FilterType.ABI }
                ?.identifier
            output.versionCode.set(appVersionCode * 10 + (abiVersionOffsets[abi] ?: 0))
        }
    }
}

dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:network"))
    // 自定义源设置子页（CustomSourceSettingsPage）由设置线挂载
    implementation(project(":core:customsource"))
    implementation(project(":core:player"))
    implementation(project(":core:ui"))
    implementation(project(":feature:search"))
    implementation(project(":feature:player"))
    implementation(project(":feature:library"))
    implementation(project(":feature:settings"))
    implementation(project(":feature:discovery"))
    implementation(project(":feature:tools"))
    implementation(project(":feature:together"))

    implementation(libs.androidx.core.ktx)
    // Baseline Profile：baselineProfiles/baseline-prof.txt 编进 APK dexopt，首启 AOT 热点
    implementation(libs.androidx.profileinstaller)
    baselineProfile(project(":baselineprofile"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    // SettingsViewModel 用到 viewModelScope（KTX 已并入 lifecycle-viewmodel，这里显式声明不靠传递依赖）
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.hilt.navigation.compose)
    implementation(libs.coil.compose)
    // 扫码登录：二维码内容本地编码成图（QQ 除外，平台直接给 PNG）
    implementation(libs.zxing.core)
    // AI 分轨推理运行时：只取 libonnxruntime.so（arm64 实测 3,735,912B，
    // .so 不压缩全额计入；现包约 21.7MB -> 约 25.5MB，守 33MB 红线）
    implementation(libs.onnxruntime.mobile)
    // StemEngine 直接用 NativeStem，显式声明不靠 core:player 的传递 api
    implementation(project(":core:native"))
    // Lyricon 歌词推送协议已 vendoring 进源码（见 version catalog 说明），
    // 这里只补它用到的协程/序列化，不再引官方 AAR
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    testImplementation(libs.junit)
    // 三核心场景 E2E：双耳 Compose UI 测试（官方 ui-test-junit4）。
    // 只进测试包与 debug 的 ComponentActivity 声明，正式包零增重。
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

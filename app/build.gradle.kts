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
}

// ---- 发布签名与版本（防泄露口径，见 RELEASE.md「防泄露硬化」） ----
// keystore 永不进仓库：CI 用 secrets.KEYSTORE_BASE64 还原成文件后，
// 经环境变量 KEYSTORE_FILE / KEYSTORE_PASSWORD / KEY_ALIAS / KEY_PASSWORD
// 注入；本地可用同名环境变量或 -P 属性。四者齐全才用正式签名，
// 缺任一则 release 回退 debug 签名并在构建日志大声警告——
// debug 签名的包只能自测，绝不能当正式版分发（签名不一致无法覆盖升级，
// 且 TamperCheck 的预期指纹也对不上）。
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

// 版本规范：正式版 versionName = 0.0.0.1（四段式，与 git tag v0.0.0.1 对齐）。
// versionCode 与 versionName 解耦、单调递增：CI 以 github.run_number 注入
// （每次分发 +1、永不回退），覆盖更新靠它判定新旧，绝不随 versionName 归零。
// CI 不注入 VERSION_NAME，下面的默认值即 debug/release 两作业的正式版本号；
// 仍可经 VERSION_CODE / VERSION_NAME 环境变量或 -P 属性注入覆盖。
val appVersionCode: Int = releaseProp("VERSION_CODE")?.toIntOrNull() ?: 2
val appVersionName: String = releaseProp("VERSION_NAME") ?: "0.0.0.1"

// TamperCheck 的预期签名指纹（SHA-256，逗号分隔可多值，轮换期并存）；
// 未注入 = 不判签名（正式 keystore 就绪后由 CI secrets 注入，见 RELEASE.md）
val expectedCertSha256: String = releaseProp("EXPECTED_CERT_SHA256") ?: ""
// 指纹已注入却没有正式签名 = 出来的 release 包必然签名不符、
// TamperCheck 判 compromised 摘凭据头（登录直连全灭）。这种
// secrets 配置不一致必须构建期大声失败，绝不静默出自废包
// （2026-12-12 release 真机「放不了歌」排查项）。
if (expectedCertSha256.isNotBlank() && !hasReleaseSigning) {
    throw GradleException(
        "EXPECTED_CERT_SHA256 已注入但未配置正式签名（KEYSTORE_FILE 等）：" +
            "此包签名必然与预期指纹不符、防篡改会摘凭据头。" +
            "请同时配置 KEYSTORE_BASE64/KEYSTORE_PASSWORD/KEY_ALIAS/KEY_PASSWORD，" +
            "或清空 EXPECTED_CERT_SHA256 走未判定路径。",
    )
}

android {
    namespace = "com.yieyu.music"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.yieyu.musicplayer"
        minSdk = 24
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "EXPECTED_CERT_SHA256", "\"$expectedCertSha256\"")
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
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures { compose = true; aidl = true; buildConfig = true }

    // .so 不解压、直接 mmap 加载：配合 native 的 16KB 页对齐，
    // 也减小安装占用（minSdk 24 已支持 extractNativeLibs=false）
    packaging { jniLibs { useLegacyPackaging = false } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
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

    implementation(libs.androidx.core.ktx)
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

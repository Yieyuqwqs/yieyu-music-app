plugins {
    alias(libs.plugins.kover)
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

// 全部从 Gradle 属性读取；CI 用 GitHub Secrets 注入，禁止硬编码
// 默认指向**实测可用**的云端解析服务（用户可在 App「设置」页运行期改，改完立即生效）
// 以前默认是 http://127.0.0.1:1101（本机 LX-Source 网关），手机上根本没这个服务 → 必然放不了歌
val musicApiBaseUrl: String = ((findProperty("musicApiBaseUrl") as String?) ?: "")
    .ifBlank { "https://c.wwwweb.top" }
val musicApiKey: String = ((findProperty("musicApiKey") as String?) ?: "")
// 网关证书固定 pin（逗号分隔 sha256/<base64>，≥2 个才启用，见 NetworkModule）；
// 不进源码，CI 用 secrets.GATEWAY_CERT_PINS 注入，本地可用 -PgatewayCertPins=
val gatewayCertPins: String = ((findProperty("gatewayCertPins") as String?)
    ?: System.getenv("GATEWAY_CERT_PINS") ?: "")

/**
 * 构建期把网关 API key 编码成 hex 再进 BuildConfig，dex 里不落明文。
 * 算法与 core:domain 的 ObfuscatedStrings 逐字节一致（xorshift32 XOR，
 * 种子两半异或），改算法三处同步（Kotlin / C++ / 这里）。
 * 诚实边界：种子在包里，这只是抬高批量扒取成本，不是保密。
 */
fun obfuscateForBuildConfig(plain: String): String {
    var state = 0x5A3C91E7 xor 0x1F6D48B2
    return plain.encodeToByteArray().joinToString("") { byte ->
        state = state xor (state shl 13)
        state = state xor (state ushr 17)
        state = state xor (state shl 5)
        "%02x".format((byte.toInt() and 0xFF) xor (state ushr 24))
    }
}
val musicApiKeyHeader: String = ((findProperty("musicApiKeyHeader") as String?) ?: "")
    // 网关（LX-Source 1.1.17）认的是 X-Request-Key；X-Api-Key 会 403
    .ifBlank { "X-Request-Key" }
val musicApiKeyInQuery: Boolean = ((findProperty("musicApiKeyInQuery") as String?) ?: "false").toBoolean()
val streamUserAgent: String = (findProperty("musicStreamUserAgent") as String?)
    ?: "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
val streamReferer: String = (findProperty("musicStreamReferer") as String?) ?: ""
// 热更新（远程配置）地址：默认指向本仓库的 remote/config.json
val remoteConfigUrl: String = (findProperty("remoteConfigUrl") as String?) ?: ""
    .ifBlank { "https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/main/remote/config.json" }

android {
    namespace = "com.yieyu.core.network"
    compileSdk = 35

    defaultConfig {
        minSdk = 24

        buildConfigField("String", "MUSIC_API_BASE_URL", "\"$musicApiBaseUrl\"")
        buildConfigField("String", "MUSIC_API_KEY_OBFUSCATED", "\"${obfuscateForBuildConfig(musicApiKey)}\"")
        buildConfigField("String", "GATEWAY_CERT_PINS", "\"$gatewayCertPins\"")
        buildConfigField("String", "MUSIC_API_KEY_HEADER", "\"$musicApiKeyHeader\"")
        buildConfigField("boolean", "MUSIC_API_KEY_IN_QUERY", "$musicApiKeyInQuery")
        buildConfigField("String", "STREAM_USER_AGENT", "\"$streamUserAgent\"")
        buildConfigField("String", "STREAM_REFERER", "\"$streamReferer\"")
        buildConfigField("String", "REMOTE_CONFIG_URL", "\"$remoteConfigUrl\"")
    }

    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    api(project(":core:domain"))
    implementation(libs.retrofit)
    implementation(libs.retrofit.serialization)
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)
    implementation(libs.kotlinx.serialization.json)
    // 用户库（收藏 / 最近播放 / 自建歌单）落盘：DataStore 天然串行化写入，比 SharedPreferences 的 apply() 更适合"边点边写"
    implementation(libs.androidx.datastore.preferences)
    // 平台账号 cookie：EncryptedSharedPreferences（Keystore 支撑），单独文件，不进备份
    implementation(libs.androidx.security.crypto)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    testImplementation(libs.junit)
}

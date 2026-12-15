plugins {
    alias(libs.plugins.kover)
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

// 全部从 Gradle 属性读取；CI 用 GitHub Secrets 注入，
// 禁止硬编码默认指向实测可用的云端解析服务用户可在 App「设置」页运行期改。
val musicApiBaseUrl: String = ((findProperty("musicApiBaseUrl") as String?) ?: "")
    .ifBlank { "https://c.wwwweb.top" }
val musicApiKey: String = ((findProperty("musicApiKey") as String?) ?: "")
// 网关证书固定 pin（逗号分隔 sha256/<base64>，≥2 个才启用，见 NetworkModule）；
// 不进源码，CI 用 secrets.GATEWAY_CERT_PINS 注入，本地可用 -PgatewayCertPins=
val gatewayCertPins: String = ((findProperty("gatewayCertPins") as String?)
    ?: System.getenv("GATEWAY_CERT_PINS") ?: "")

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

        buildConfigField("String", "GATEWAY_CERT_PINS", "\"$gatewayCertPins\"")
        buildConfigField("boolean", "MUSIC_API_KEY_IN_QUERY", "$musicApiKeyInQuery")
        buildConfigField("String", "STREAM_USER_AGENT", "\"$streamUserAgent\"")
        buildConfigField("String", "STREAM_REFERER", "\"$streamReferer\"")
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
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    // 用户库（收藏 / 最近播放 / 自建歌单）落盘：DataStore 天然串行化写入，比 SharedPreferences 的 apply() 更适合"边点边写"
    implementation(libs.androidx.datastore.preferences)
    // 平台账号 cookie：EncryptedSharedPreferences（Keystore 支撑），单独文件，不进备份
    implementation(libs.androidx.security.crypto)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    testImplementation(libs.junit)
    // JVM 单测用 native 桥类（解密桩由根项目注入 test 源集）
    testImplementation(project(":core:native"))
}

// 构建期注入值多态生成（运行时生成、无静态密文串）：种子=CI secret+commit。
val obfuscationSeed: String = System.getenv("OBFUSCATION_SEED") ?: ""
val obfuscationCommit: String =
    System.getenv("OBFUSCATION_COMMIT") ?: System.getenv("GITHUB_SHA")
        ?: ProcessBuilder("git", "rev-parse", "HEAD").directory(rootProject.projectDir)
            .start().inputStream.bufferedReader().readText().trim()
            .ifBlank { "local" }
val externalGenDir = layout.buildDirectory.dir("generated/obfuscation/external")
val generateExternalStrings by tasks.registering(Exec::class) {
    inputs.property("seed", obfuscationSeed)
    inputs.property("commit", obfuscationCommit)
    inputs.property("baseUrl", musicApiBaseUrl)
    inputs.property("keyHeader", musicApiKeyHeader)
    inputs.property("remoteConfigUrl", remoteConfigUrl)
    inputs.property("apiKey", musicApiKey)
    inputs.file(rootProject.file("scripts/obfuscation.py"))
    outputs.dir(externalGenDir)
    environment("OBFUSCATION_SEED", obfuscationSeed)
    environment("OBFUSCATION_COMMIT", obfuscationCommit)
    environment("OBF_EXTERNAL_BASE_URL", musicApiBaseUrl)
    environment("OBF_EXTERNAL_KEY_HEADER", musicApiKeyHeader)
    environment("OBF_EXTERNAL_REMOTE_CONFIG_URL", remoteConfigUrl)
    environment("OBF_EXTERNAL_API_KEY", musicApiKey)
    commandLine(
        "python3", rootProject.file("scripts/obfuscation.py").absolutePath,
        "external", externalGenDir.get().asFile.absolutePath,
    )
}
android {
    sourceSets {
        getByName("main") {
            java.srcDir(externalGenDir)
        }
    }
}
tasks.matching {
    it.name.startsWith("compile") || it.name.startsWith("ksp") ||
        it.name.contains("lint", ignoreCase = true)
}.configureEach { dependsOn(generateExternalStrings) }

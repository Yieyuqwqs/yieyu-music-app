plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.yieyu.core.network"
    compileSdk = 35
    defaultConfig {
        minSdk = 24
        // 接真实后端：改这里 + 把 USE_MOCK_API 置 false
        buildConfigField("String", "MUSIC_API_BASE_URL", "\"https://music-api.example.com/\"")
        // true = 走内置 Mock 数据，App 开箱可跑
        buildConfigField("boolean", "USE_MOCK_API", "true")
    }
    buildTypes {
        release {
            // 正式包默认要求真实接口；仍想用 Mock 改成 true 即可
            buildConfigField("boolean", "USE_MOCK_API", "false")
        }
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
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    testImplementation(libs.junit)
}

plugins {
    alias(libs.plugins.kover)
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.yieyu.core.player"
    compileSdk = 37
    compileSdkMinor = 0
    defaultConfig {
        minSdk = 24
        // 通知栏控制只能在真机/模拟器上验：按钮、自绘布局、PendingIntent 都是运行时的东西
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
    lint {
        // ResolvingDataSource 属于 Media3 Unstable API，只是 lint 提示，不影响编译
        disable += "UnsafeOptInUsageError"
    }
}

dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:native"))
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.datasource)
    // 播放流走 OkHttp 与解析共用连接池（秒播：同 CDN 复用 TLS 连接）
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.okhttp)
    implementation(libs.androidx.media3.session)
    // 自研前台通知要直接构造 NotificationCompat（Media3 的 MediaStyle 也依赖它）
    implementation(libs.androidx.core.ktx)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.hilt.android)
    // LocalMusicViewModel 的 viewModelScope
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    ksp(libs.hilt.compiler)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}

plugins {
    alias(libs.plugins.kover)
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.yieyu.feature.player"
    compileSdk = 37
    compileSdkMinor = 0
    defaultConfig { minSdk = 24 }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
}

dependencies {
    implementation(project(":core:domain"))
    // EQ/耳机/扩展器等 5 文件直用 NativeAudioBridge：显式声明，不靠 core:player 透传（架构 R5）
    implementation(project(":core:native"))
    implementation(project(":core:ui"))
    implementation(project(":core:player"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.runtime.compose)
    // repeatOnLifecycle：流体可视化订阅频谱，显式声明不靠传递依赖
    implementation(libs.androidx.lifecycle.runtime.ktx)
    // BackHandler：歌词层系统返回先回封面
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.hilt.navigation.compose)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.coil.compose)
    // 歌词海报分享走 FileProvider，显式声明不靠传递依赖
    implementation(libs.androidx.core.ktx)

    testImplementation(libs.junit)
}

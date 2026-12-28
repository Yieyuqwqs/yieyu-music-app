plugins {
    alias(libs.plugins.kover)
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.yieyu.core.ui"
    compileSdk = 35
    defaultConfig { minSdk = 24 }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    api(platform(libs.androidx.compose.bom))
    api(libs.androidx.compose.ui)
    api(libs.androidx.compose.material3)
    // 本模块直接用到：Canvas / LazyColumn（foundation）、
    // animateColorAsState / rememberInfiniteTransition（animation）
    api(libs.androidx.compose.foundation)
    api(libs.androidx.compose.animation)
    implementation(project(":core:domain"))
    // MviViewModel 基类（原 core:mvi 并入本模块）：子类在 feature，ViewModel 类型须可见
    api(libs.androidx.lifecycle.viewmodel.ktx)
    // 歌词居中/弹簧纯数学在 C++（NativeLyricCenter）
    implementation(project(":core:native"))
    implementation(libs.coil.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.palette)
    // AppBackground 漂移的前台判断（LocalLifecycleOwner）
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.hilt.android)
    // 动态视频壁纸背景层（ExoPlayer 静音循环）
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.common)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    testImplementation(libs.junit)
    // MviViewModelTest 的 viewModelScope Main 调度器靠 coroutines-test 注入
    testImplementation(libs.kotlinx.coroutines.test)
    ksp(libs.hilt.compiler)
}

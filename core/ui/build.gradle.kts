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
    implementation(libs.coil.compose)
    // SettingsRows 密码显隐眼睛图标
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.palette)
    // AppBackground 漂移的前台判断（LocalLifecycleOwner）
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.hilt.android)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    testImplementation(libs.junit)
    // MviViewModelTest 的 viewModelScope Main 调度器靠 coroutines-test 注入
    testImplementation(libs.kotlinx.coroutines.test)
    ksp(libs.hilt.compiler)
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    // Lyricon vendoring 协议模型用 @Parcelize / @Serializable
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.yieyu.music"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.yieyu.musicplayer"
        minSdk = 24
        targetSdk = 35
        versionCode = 2
        versionName = "1.0.1"
    }

    buildTypes {
        release {
            // 个人项目：release 复用 debug 签名，正式发布需换成自己的 keystore
            signingConfig = signingConfigs.getByName("debug")
            // R8：混淆 + 代码裁剪 + 资源压缩（规则见 proguard-rules.pro）
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures { compose = true; aidl = true }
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
}

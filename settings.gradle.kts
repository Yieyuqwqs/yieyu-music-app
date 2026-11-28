pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "YieYuMusic"

include(":app")
include(":core:domain")   // 纯 Kotlin，零 Android 依赖
include(":core:mvi")      // MVI 基类
include(":core:network")  // Retrofit 数据层
include(":core:native")   // C/C++ JNI：FFT 频谱 + 增益
include(":core:ui")        // 共享 UI：水墨背景 / 主题
include(":core:player")   // ExoPlayer 封装
include(":feature:search")
include(":feature:player")

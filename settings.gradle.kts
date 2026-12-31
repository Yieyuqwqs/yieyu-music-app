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
include(":core:network")  // OkHttp 数据层
include(":core:native")   // C/C++ JNI：FFT 频谱 + 增益
include(":core:ui")        // 共享 UI：水墨背景 / 主题
include(":core:player")   // ExoPlayer 封装
include(":core:customsource") // 落雪式 JS 自定义源：沙箱引擎 + 脚本生命周期（唯一允许 JS 引擎的模块）
include(":feature:search")
include(":feature:player")
include(":feature:together")
include(":feature:tools")
include(":feature:discovery")
include(":feature:settings")
include(":feature:library")
include(":baselineprofile") // Baseline Profile 生成器（只进测试包，不进正式包）

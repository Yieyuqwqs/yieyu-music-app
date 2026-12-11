plugins {
    alias(libs.plugins.kover)
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(libs.javax.inject)
    // LibraryRepository 暴露 StateFlow。kotlinx-coroutines-core 是纯 Kotlin，
    // 不引入任何 Android 依赖，域层的「零 Android」约束不破。
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
}

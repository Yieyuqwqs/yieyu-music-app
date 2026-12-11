plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.parcelize) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
    // 覆盖率聚合在根项目：各模块各自 apply 同一插件（见各 build.gradle.kts），
    // 根项目用 kover(project(...)) 把全部模块并成一份总报告。
    // 版本钉死理由见 version catalog 的 kover 注释。
    alias(libs.plugins.kover)
}

// 覆盖率总报告包含全部模块（含 app/ui/mvi 的新单测）。不设 verify 硬门槛：
// 先看 CI 首跑的真实数字，再决定防倒退下限，避免拍脑袋的门槛挂 CI。
dependencies {
    kover(project(":app"))
    kover(project(":core:domain"))
    kover(project(":core:mvi"))
    kover(project(":core:network"))
    kover(project(":core:native"))
    kover(project(":core:ui"))
    kover(project(":core:player"))
    kover(project(":core:customsource"))
    kover(project(":feature:search"))
    kover(project(":feature:player"))
}

kover {
    reports {
        filters {
            excludes {
                // 生成代码不进分母：Hilt 工厂/注入器、BuildConfig、序列化生成类；
                // 它们永远不会被单测直接覆盖，算进去只会把数字灌水。
                // Lyricon 是 vendoring 的第三方协议实现（见 catalog 说明），同样排除。
                classes(
                    "*.BuildConfig",
                    "*_HiltModules*",
                    "Hilt_*",
                    "*_Factory",
                    "*_MembersInjector",
                    "*\$\$serializer",
                    "io.github.proify.lyricon.*",
                )
            }
        }
    }
}

package com.yieyu.music

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings


internal fun requestIgnoreBatteryOptimizations(context: Context) {
    // 直接弹系统放行框（需清单声明 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS）；
    // 某些 ROM 拦截时退到电池优化列表页让用户手动找本应用
    val direct = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.fromParts("package", context.packageName, null),
    )
    runCatching { context.startActivity(direct) }.onFailure {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}

// ---------------------------------------------------------------- 账号与音源

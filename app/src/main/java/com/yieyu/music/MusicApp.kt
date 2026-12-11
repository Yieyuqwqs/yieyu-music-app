package com.yieyu.music

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.util.Log
import com.yieyu.core.network.config.RemoteConfigRepository
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class MusicApp : Application() {

    /** 热更新（远程配置）：启动时后台拉一次，失败静默 */
    @Inject
    lateinit var remoteConfig: RemoteConfigRepository

    override fun onCreate() {
        super.onCreate()
        // 崩溃页的独立进程也会走 Application.onCreate：那里只装崩溃捕获，
        // 不拉远程配置、不跑原生自检、不清空启动打点文件（那是主进程崩溃的证据）
        if (isCrashProcess()) {
            CrashHandler.install(this)
            return
        }
        runCatching { remoteConfig.refreshAsync() }
        // 桌面歌词冷启动恢复：期望开着且悬浮窗权限还在就拉起悬浮窗；
        // 后台进程启动等场景拉不起来也静默（进设置页会再恢复），不拖垮启动
        runCatching {
            DesktopLyricStore.init(this)
            if (DesktopLyricStore.settings.value.enabled) {
                DesktopLyricController.start(this)
            }
        }
        CrashHandler.install(this)
        StartupTracer.init(this)
        StartupTracer.mark("App: before NativeSelfCheck")
        runCatching { NativeSelfCheck.run() }
            .onFailure { Log.e("yieyu-native", "自检异常", it) }
        StartupTracer.mark("App: after NativeSelfCheck")
    }

    private fun isCrashProcess(): Boolean {
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            val manager = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            manager?.runningAppProcesses
                ?.firstOrNull { it.pid == android.os.Process.myPid() }
                ?.processName
        }
        return processName?.endsWith(":crash") == true
    }
}

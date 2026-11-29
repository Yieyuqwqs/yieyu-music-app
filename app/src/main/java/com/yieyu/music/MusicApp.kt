package com.yieyu.music

import android.app.Application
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
        runCatching { remoteConfig.refreshAsync() }
        CrashHandler.install(this)
        StartupTracer.init(this)
        StartupTracer.mark("App: before NativeSelfCheck")
        runCatching { NativeSelfCheck.run() }
            .onFailure { Log.e("yieyu-native", "自检异常", it) }
        StartupTracer.mark("App: after NativeSelfCheck")
    }
}

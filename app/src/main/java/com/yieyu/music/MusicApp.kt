package com.yieyu.music

import android.app.Application
import android.util.Log
import dagger.hilt.android.HiltAndroidApp

@HiltAndroidApp
class MusicApp : Application() {

    override fun onCreate() {
        super.onCreate()
        CrashHandler.install(this)
        StartupTracer.init(this)
        StartupTracer.mark("App: before NativeSelfCheck")
        runCatching { NativeSelfCheck.run() }
            .onFailure { Log.e("yieyu-native", "自检异常", it) }
        StartupTracer.mark("App: after NativeSelfCheck")
    }
}

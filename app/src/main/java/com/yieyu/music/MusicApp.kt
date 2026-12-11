package com.yieyu.music

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Looper
import android.os.MessageQueue
import com.yieyu.core.network.config.RemoteConfigRepository
import com.yieyu.core.network.net.ConnectionWarmer
import com.yieyu.music.widget.NowPlayingWidgetUpdater
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import javax.inject.Provider

@HiltAndroidApp
class MusicApp : Application() {

    // 全部走 Provider 懒注入：Application.onCreate 只装崩溃捕获 + 读
    // 首帧必需的 AppPrefs；十几个控制器的构造（各自读一份 prefs、
    // 多数还会连带构造 MusicPlayer 单例）延后到主线程首次空闲
    // （首帧已上屏）再逐个 start。它们观察的都是 StateFlow，
    // 晚启动会立刻拿到当前值补齐，不丢状态；进程被通知/小组件/
    // 耳机冷拉起时没有首帧，主队列同样会空闲，照常启动。
    @Inject
    lateinit var remoteConfig: Provider<RemoteConfigRepository>

    @Inject
    lateinit var connectionWarmer: Provider<ConnectionWarmer>

    @Inject
    lateinit var widgetUpdater: Provider<NowPlayingWidgetUpdater>

    @Inject
    lateinit var lyricPushController: Provider<LyricPushController>

    @Inject
    lateinit var tapSkipController: Provider<TapSkipController>

    @Inject
    lateinit var shakeSkipController: Provider<ShakeSkipController>

    @Inject
    lateinit var earPresenceController: Provider<EarPresenceController>

    @Inject
    lateinit var focusController: Provider<FocusController>

    @Inject
    lateinit var cacheManager: Provider<CacheManager>

    @Inject
    lateinit var smartCacheManager: Provider<SmartCacheManager>

    @Inject
    lateinit var deviceSceneController: Provider<DeviceSceneController>

    @Inject
    lateinit var smartRadioController: Provider<SmartRadioController>

    @Inject
    lateinit var timeCapsuleStore: Provider<TimeCapsuleStore>

    @Inject
    lateinit var noiseMixController: Provider<com.yieyu.core.player.NoiseMixController>

    override fun onCreate() {
        super.onCreate()
        // 崩溃捕获最先装：后面任何一步崩了都要有记录（旧实现装在最后，
        // 启动期崩溃恰好落在没捕获的窗口里）
        CrashHandler.install(this)
        // 崩溃页的独立进程也会走 Application.onCreate：那里只装崩溃捕获，
        // 不拉远程配置、不拉起桌面歌词/小组件等主进程的东西
        if (isCrashProcess()) return
        // 防篡改自检（签名/注入）：结论写 SecurityState，网络层据此摘凭据头；
        // debug 构建与软信号只记日志不降级，口径见 TamperCheck
        runCatching { TamperCheck.run(this) }
        AppPrefs.init(this)
        Looper.myQueue().addIdleHandler(
            object : MessageQueue.IdleHandler {
                override fun queueIdle(): Boolean {
                    startDeferredControllers()
                    return false // 只跑一次
                }
            },
        )
    }

    /**
     * 非首帧必需的启动工作，首帧上屏后主线程空闲时执行。
     * 每个控制器开关关时 start() 本就只挂观察；这里再把构造本身
     * 移出冷启动关键路径。单步失败不拖垮其余（与旧行为一致）。
     */
    private fun startDeferredControllers() {
        runCatching { remoteConfig.get().refreshAsync() }
        // 秒播：首帧已上屏、主线程空闲时预热网关/平台连接（DNS+TCP+TLS
        // 提前进连接池），用户搜完点歌时解析请求直接复用热连接。
        // 搜索页是启动页，这一步同时覆盖「进入搜索页」时机；节流在
        // ConnectionWarmer 内部，重复触发无害。
        runCatching { connectionWarmer.get().warmUp() }
        runCatching { widgetUpdater.get().start() }
        runCatching { lyricPushController.get().start() }
        runCatching { tapSkipController.get().start() }
        runCatching { shakeSkipController.get().start() }
        runCatching { earPresenceController.get().start() }
        runCatching { focusController.get().start() }
        runCatching { deviceSceneController.get().start() }
        runCatching { noiseMixController.get().start() }
        runCatching { smartCacheManager.get().start() }
        runCatching { smartRadioController.get().start() }
        runCatching { timeCapsuleStore.get().start() }
        // 缓存上限：后台执行一次淘汰（设置里改上限时也会立即执行）
        val cacheLimitMb = AppPrefs.cacheLimitMb(this)
        if (cacheLimitMb > 0) {
            Thread {
                runCatching { cacheManager.get().enforceLimit(cacheLimitMb) }
            }.start()
        }
        // 桌面歌词冷启动恢复：期望开着且悬浮窗权限还在就拉起悬浮窗；
        // 后台进程启动等场景拉不起来也静默（进设置页会再恢复）
        runCatching {
            DesktopLyricStore.init(this)
            if (DesktopLyricStore.settings.value.enabled) {
                DesktopLyricController.start(this)
            }
        }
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

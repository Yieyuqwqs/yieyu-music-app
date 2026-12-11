package com.yieyu.music

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import com.yieyu.core.network.config.RemoteConfigRepository
import com.yieyu.music.widget.NowPlayingWidgetUpdater
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class MusicApp : Application() {

    /** 热更新（远程配置）：启动时后台拉一次，失败静默 */
    @Inject
    lateinit var remoteConfig: RemoteConfigRepository

    /**
     * 桌面小组件更新器。注入本身很轻（播放器/歌词仓库是 Provider 懒注入），
     * start() 里先查桌面上有没有小组件，没有就什么都不碰；
     * 有才观察播放状态——进程被杀后靠通知/耳机/小组件按钮冷启动时，
     * 小组件能自己恢复跟随，不用等用户打开 App。
     */
    @Inject
    lateinit var widgetUpdater: NowPlayingWidgetUpdater

    /** Lyricon/音乐上岛推送：开关都关时 start() 只挂观察，不创建 Provider */
    @Inject
    lateinit var lyricPushController: LyricPushController

    /** 敲击切歌：开关默认关，关时 start() 不注册传感器 */
    @Inject
    lateinit var tapSkipController: TapSkipController

    /** 摇一摇/耳机断开续播：开关默认关，关时 start() 不注册传感器/路由回调 */
    @Inject
    lateinit var shakeSkipController: ShakeSkipController

    @Inject
    lateinit var earPresenceController: EarPresenceController

    /** 番茄专注：start() 恢复被进程回收打断的会话（没会话则无事） */
    @Inject
    lateinit var focusController: FocusController

    @Inject
    lateinit var cacheManager: CacheManager

    /** 智能离线缓存：开关关时 start() 只挂观察不下载 */
    @Inject
    lateinit var smartCacheManager: SmartCacheManager

    /** 蓝牙场景（耳机/音箱音量+EQ 自动切换）：开关关时只挂设备监听不套用 */
    @Inject
    lateinit var deviceSceneController: DeviceSceneController

    /** 智能续播电台：开关默认关，关时 start() 不挂轮询 */
    @Inject
    lateinit var smartRadioController: SmartRadioController

    /** 时间胶囊：start() 重排程到期提醒并补发已到期的 */
    @Inject
    lateinit var timeCapsuleStore: TimeCapsuleStore

    /** 白噪音混音：开关关时只挂观察，音乐在播才叠加合成底噪 */
    @Inject
    lateinit var noiseMixController: com.yieyu.core.player.NoiseMixController

    override fun onCreate() {
        super.onCreate()
        // 崩溃页的独立进程也会走 Application.onCreate：那里只装崩溃捕获，
        // 不拉远程配置、不拉起桌面歌词/小组件等主进程的东西
        if (isCrashProcess()) {
            CrashHandler.install(this)
            return
        }
        AppPrefs.init(this)
        runCatching { remoteConfig.refreshAsync() }
        runCatching { widgetUpdater.start() }
        runCatching { lyricPushController.start() }
        runCatching { tapSkipController.start() }
        runCatching { shakeSkipController.start() }
        runCatching { earPresenceController.start() }
        runCatching { focusController.start() }
        runCatching { deviceSceneController.start() }
        runCatching { noiseMixController.start() }
        runCatching { smartCacheManager.start() }
        runCatching { smartRadioController.start() }
        runCatching { timeCapsuleStore.start() }
        // 缓存上限：启动时后台执行一次淘汰（设置里改上限时也会立即执行）
        val cacheLimitMb = AppPrefs.cacheLimitMb(this)
        if (cacheLimitMb > 0) {
            Thread {
                runCatching { cacheManager.enforceLimit(cacheLimitMb) }
            }.start()
        }
        // 桌面歌词冷启动恢复：期望开着且悬浮窗权限还在就拉起悬浮窗；
        // 后台进程启动等场景拉不起来也静默（进设置页会再恢复），不拖垮启动
        runCatching {
            DesktopLyricStore.init(this)
            if (DesktopLyricStore.settings.value.enabled) {
                DesktopLyricController.start(this)
            }
        }
        CrashHandler.install(this)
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

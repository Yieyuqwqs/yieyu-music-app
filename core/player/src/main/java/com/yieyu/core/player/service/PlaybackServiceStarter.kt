package com.yieyu.core.player.service

import android.content.Context
import android.content.Intent
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 把 [PlaybackService] 真正拉起来——**没有它，通知栏永远是空的**。
 *
 * ## 为什么需要这个类（真机踩过，症状极具迷惑性）
 * 首页能放歌、有进度、有频谱、自检行一切正常，但下拉通知栏里没有媒体通知。
 * 根因不是通知构建失败，也不是渠道被关：**没有任何代码启动过 PlaybackService**。
 *
 * 因为 ExoPlayer 是 Hilt 单例，UI 直接操作它就出声了；而 `MediaSession`、
 * 通知、锁屏控制、耳机按键全部挂在 `MediaSessionService` 上。服务不活，它们都不存在。
 * 自检行当时显示 `ntf=0 nerr=-`（我们压根没构建过通知），就是这个状态。
 *
 * ## 为什么不在这里调 startForegroundService
 * media3 1.4.1 的 `MediaNotificationManager.startForeground()` 自己会调
 * `ContextCompat.startForegroundService` + `setForegroundServiceNotification`。
 * 我们只要把服务叫起来，前台化由 media3 负责，避免两边抢 `startForeground`。
 */
@Singleton
class PlaybackServiceStarter @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    /** 幂等：重复调用只是再发一次 startService，系统不会多起实例 */
    fun ensureStarted() {
        val intent = Intent(context, PlaybackService::class.java)
        runCatching { context.startService(intent) }
            .onFailure { NotificationProbe.noteServiceStartFailure(it) }
    }
}

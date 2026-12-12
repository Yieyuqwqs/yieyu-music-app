package com.yieyu.core.player.service

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 把 [PlaybackService] 真正拉起来——**没有它，通知栏永远是空的**。
 *
 * ## 为什么需要这个类（真机踩过，症状极具迷惑性）
 * 首页能放歌、有进度、有频谱，但下拉通知栏里没有媒体通知。
 * 根因不是通知构建失败，也不是渠道被关：**没有任何代码启动过 PlaybackService**。
 *
 * 因为 ExoPlayer 是 Hilt 单例，UI 直接操作它就出声了；而 `MediaSession`、
 * 通知、锁屏控制、耳机按键全部挂在 `MediaSessionService` 上。服务不活，它们都不存在。
 *
 * ## 后台路径
 * API 26+ 后台 `startService` 直接抛 IllegalStateException（通知按钮/遥控在后台
 * resume 时服务起不来、进程可被回收）。所以「即将播放」时走
 * `startForegroundService`，media3 的通知管理器随即 `startForeground`；
 * 暂停态/仅建队列时不盲目 FGS（5 秒内不前台化会超时崩溃），走普通 startService。
 * 服务已在运行时（[PlaybackService.isRunning]）直接返回，不重复启动。
 */
@Singleton
class PlaybackServiceStarter @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    /**
     * 幂等拉起服务。
     * @param foreground true = 即将播放，用 startForegroundService（后台也能起，
     * media3 会立刻前台化）；false = 普通启动（前台场景建队列等）。
     */
    fun ensureStarted(foreground: Boolean = false) {
        if (PlaybackService.isRunning) {
            // 服务活着 ≠ 通知还在：息屏被 ROM 清掉/用户划掉后播放状态不变，
            // media3 不会自己补发。每次「即将播放/建队列」顺手幂等重发一次
            // （同 ID、服务内 1.5s 去重），锁屏播控靠事件恢复，不靠轮询。
            PlaybackService.requestNotificationRefresh()
            return
        }
        val intent = Intent(context, PlaybackService::class.java)
        // 起不来不抛（后台启动限制等）：isRunning 仍为 false，下次 ensureStarted 会重试
        runCatching {
            if (foreground) {
                // 标记这是手动 FGS：服务须在 5 秒内自己 startForeground
                // 兑现契约（见 PlaybackService.onStartCommand），
                // media3 只在真播起来时才前台化，解析慢了会超时崩进程
                intent.action = PlaybackService.ACTION_FOREGROUND_START
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        }
    }
}

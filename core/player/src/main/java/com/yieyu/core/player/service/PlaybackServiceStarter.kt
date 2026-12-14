package com.yieyu.core.player.service

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** 把 [PlaybackService] 真正拉起来——没有它，通知栏永远是空的。## 为什么需要这个类（真机踩过，
 * 症状极具迷惑性）首页能放歌、有进度、有频谱，但下拉通知栏里没有媒体通知。 */
@Singleton
class PlaybackServiceStarter @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    /** 幂等拉起服务。@param foreground true = 即将播放，
     * 用 startForegroundService（后台也能起， media3 会立刻前台化）；false = 普通启动（前台场景建队列等）。 */
    fun ensureStarted(foreground: Boolean = false) {
        if (PlaybackService.isRunning) {
            // 服务活着 ≠ 通知还在：息屏被 ROM 清掉/用户划掉后播放状态不变，
            // media3 不会自己补发。每次「即将播放/建队列」顺手幂等重发一次（同 ID、服务内 1.5s 去重），锁屏播控靠事件恢复，不靠轮询。
            PlaybackService.requestNotificationRefresh()
            return
        }
        val intent = Intent(context, PlaybackService::class.java)
        // 起不来不抛（后台启动限制等）：isRunning 仍为 false，下次 ensureStarted 会重试
        runCatching {
            if (foreground) {
                // 标记这是手动 FGS：服务须在 5 秒内自己 startForeground 兑现契约（见
                // PlaybackService.onStartCommand）， media3 只在真播起来时才前台化，解析慢了会超时崩进程
                intent.action = PlaybackService.ACTION_FOREGROUND_START
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        }
    }
}

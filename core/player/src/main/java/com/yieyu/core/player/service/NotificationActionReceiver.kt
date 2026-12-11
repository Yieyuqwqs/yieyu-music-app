package com.yieyu.core.player.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * 桌面小组件播控按钮的入口（显式广播，exported=false）。
 *
 * 媒体通知的三动作已回归 MediaSession 通道（Provider 里
 * `actionFactory.createMediaAction`），不再走这里；小组件的 RemoteViews
 * 只能塞 PendingIntent，所以保留这个接收器给它用，动作语义与通知一致。
 *
 * ## 为什么用 `goAsync` 而不是直接调
 * `MusicPlayer.toggle()` 是主线程安全的，但接收器生命周期只有几毫秒；
 * 这里几个调用都是同步投递到播放器内部队列的，不需要 goAsync。
 */
@AndroidEntryPoint
class NotificationActionReceiver : BroadcastReceiver() {

    @Inject
    lateinit var musicPlayer: MusicPlayer

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_TOGGLE -> musicPlayer.toggle()
            ACTION_NEXT -> musicPlayer.next()
            ACTION_PREVIOUS -> musicPlayer.previous()
            else -> return
        }
    }

    companion object {
        const val ACTION_TOGGLE = "com.yieyu.action.notification.TOGGLE"
        const val ACTION_NEXT = "com.yieyu.action.notification.NEXT"
        const val ACTION_PREVIOUS = "com.yieyu.action.notification.PREVIOUS"
    }
}

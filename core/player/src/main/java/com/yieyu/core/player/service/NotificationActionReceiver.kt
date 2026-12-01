package com.yieyu.core.player.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * 自绘通知上的按钮入口。
 *
 * ## 为什么自己写这个接收器
 * 自绘的通知（RemoteViews）**不能**直接用 `NotificationCompat.Action`，
 * 只能自己塞 PendingIntent。media3 提供了"把点击变成媒体按键事件"的内部工具，
 * 但那是库内部 API（不同版本签名会变，这次编译就是这么红的）。
 * 这里改成自己的显式广播：包内可见（exported=false）、动作有限、行为可读。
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

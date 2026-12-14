package com.yieyu.core.player.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** 桌面小组件播控按钮的入口（显式广播，exported=false）。 */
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

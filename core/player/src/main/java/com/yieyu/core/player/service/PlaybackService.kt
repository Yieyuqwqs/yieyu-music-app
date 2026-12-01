package com.yieyu.core.player.service

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.yieyu.core.player.ExoMusicPlayer
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * 后台播放服务：
 * 1. 把全局唯一的 ExoPlayer 交给 MediaSession，切后台继续播；
 * 2. Media3 自动生成 MediaStyle 通知（播放 / 暂停 / 上一首 / 下一首），
 *    因为队列是真实的 ExoPlayer playlist，所以通知栏切歌可用。
 */
@AndroidEntryPoint
class PlaybackService : MediaSessionService() {

    @Inject
    lateinit var musicPlayer: ExoMusicPlayer

    private var mediaSession: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        // 自检行靠这个字段判断"服务到底活没活"（服务不活 → 通知永远不会有）
        NotificationProbe.noteServiceRunning(true)
        // 自研通知：自己的渠道/动作集 + 按语义指纹缓存（避免每次状态变化重建）
        setMediaNotificationProvider(YieyuMediaNotificationProvider(this))
        val sessionActivity: PendingIntent? = packageManager

            .getLaunchIntentForPackage(packageName)
            ?.let { intent ->
                PendingIntent.getActivity(
                    this,
                    0,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }

        mediaSession = MediaSession.Builder(this, musicPlayer.player)
            .apply { sessionActivity?.let { setSessionActivity(it) } }
            .build()

        // 通知链的开关是「有没有 controller 连进来」。现在由 SessionMusicPlayer（UI 入口）
        // 主动连会话，服务这边不再自连——自连只是把症状盖住，遥控永远接不上。
    }

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult {
        NotificationProbe.noteControllers(session.connectedControllers.size)
        return super.onConnect(session, controller)
    }

    override fun onDisconnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
        super.onDisconnect(session, controller)
        NotificationProbe.noteControllers(session.connectedControllers.size)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        NotificationProbe.noteServiceRunning(false)
        mediaSession?.run {
            // 播放器是全局单例，这里只释放会话，不 release ExoPlayer
            player.pause()
            release()
        }
        mediaSession = null
        super.onDestroy()
    }
}

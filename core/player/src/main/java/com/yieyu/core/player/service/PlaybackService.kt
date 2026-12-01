package com.yieyu.core.player.service

import android.app.PendingIntent
import android.content.Intent
import androidx.core.content.ContextCompat
import android.content.ComponentName
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionToken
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

    /**
     * 只为"让通知出现"而存在的控制器。
     *
     * media3 的契约写得很清楚（MediaSessionService.onGetSession 的 javadoc）：
     * **只有当有 MediaController 用本服务的 SessionToken 连进来时**，服务才会把
     * onGetSession 返回的会话纳入管理；而被纳入管理，才会有内部通知控制器、
     * 才会有 updateNotification。
     *
     * 我们的 UI 直接操作 Hilt 单例 ExoPlayer（不上 controller），于是从来没有
     * 任何 controller 连进来 → 会话不被接管 → 通知永远不出现。
     * 真机读数正好对上：svc=RUNNING（服务活着）、ch=low（渠道建了）、nago=-（通知从没构建）。
     */
    private var notificationController: MediaController? = null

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

        // 连一个自己的 controller：这是 media3 通知链的"开关"，不是多余的东西
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        future.addListener(
            {
                notificationController = runCatching { future.get() }.getOrNull()
                NotificationProbe.noteControllers(mediaSession?.connectedControllers?.size ?: 0)
            },
            ContextCompat.getMainExecutor(this),
        )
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
        notificationController?.release()
        notificationController = null
        mediaSession?.run {
            // 播放器是全局单例，这里只释放会话，不 release ExoPlayer
            player.pause()
            release()
        }
        mediaSession = null
        super.onDestroy()
    }
}

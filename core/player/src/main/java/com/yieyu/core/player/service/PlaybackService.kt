package com.yieyu.core.player.service

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.yieyu.core.domain.util.PlaybackIntents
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
                // 通知点击直达播放页：extra 契约（app 组 MainActivity 接，
                // onCreate/onNewIntent 读 EXTRA_OPEN_PLAYER=true 后导航到播放页并消费掉）。
                // SINGLE_TOP 保证已在前台时走 onNewIntent 而不是叠一个新实例。
                intent.putExtra(EXTRA_OPEN_PLAYER, true)
                intent.addFlags(
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
                PendingIntent.getActivity(
                    this,
                    0,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }

        mediaSession = MediaSession.Builder(this, musicPlayer.player)
            .apply { sessionActivity?.let { setSessionActivity(it) } }
            .setCallback(sessionCallback)
            .build()

        // 通知链的开关是「有没有 controller 连进来」。现在由 SessionMusicPlayer（UI 入口）
        // 主动连会话，服务这边不再自连——自连只是把症状盖住，遥控永远接不上。
    }

    /**
     * 会话回调：onConnect/onDisconnect 属于 MediaSession.Callback，不属于 MediaSessionService
     * （#478 就红在这——按印象写在服务上，编译器只说 overrides nothing）。
     *
     * 这里只做一件事：把"当前有几个 controller 连进来"写进自检行的 ctl 字段。
     * 这个数就是通知链有没有被接管的直接证据，比截图猜强得多。
     */
    private val sessionCallback = object : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            // 回调发生时新 controller 还没计入 connectedControllers，+1 是本次连接
            NotificationProbe.noteControllers(session.connectedControllers.size + 1)
            return super.onConnect(session, controller)
        }

        override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
            // 这里 connectedControllers 已经包含刚连上的那个，读数最准
            NotificationProbe.noteControllers(session.connectedControllers.size)
        }

        override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
            // media3 的方法名是 onDisconnected（不是 onDisconnect）——#479 就红在这一个 d 上
            NotificationProbe.noteControllers((session.connectedControllers.size - 1).coerceAtLeast(0))
        }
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
        NotificationProbe.noteControllers(0)
        mediaSession?.run {
            // 播放器是全局单例：只释放会话，不 pause、不 release ExoPlayer。
            // 服务被系统回收时无条件 pause 会清掉 playWhenReady，
            // 服务重建后无法续播；暂停决策归用户动作/onTaskRemoved。
            release()
        }
        mediaSession = null
        super.onDestroy()
    }

    companion object {
        /** 通知点击带此 extra（true）= 打开播放页；MainActivity 消费后应 removeExtra */
        const val EXTRA_OPEN_PLAYER = PlaybackIntents.EXTRA_OPEN_PLAYER
    }
}

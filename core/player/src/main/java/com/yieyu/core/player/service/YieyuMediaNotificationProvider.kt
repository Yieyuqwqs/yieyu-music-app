package com.yieyu.core.player.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import com.google.common.collect.ImmutableList

/**
 * 自研前台媒体通知（P4-2 第一步）。
 *
 * 现状与取舍：
 * - Media3 默认的 MediaStyle 通知样式与 App 主题脱节，而且每次状态变化都会**重建**一遍
 *   Notification（等于在主线程反复做布局），切歌频繁时就是可见卡顿。
 * - 这里先拿到控制权：自己的渠道、自己的图标与动作集、**按语义指纹缓存**。
 *   RemoteViews 自绘版式放到视觉规范定稿后再上（`design/NOTIFICATION.md` 三、四节），
 *   因为自绘布局一旦资源和图标缺失会在运行时崩，比"样式普通"危险得多。
 *
 * 不做的事（照规格）：
 * - 不做每秒进度刷新（进度由系统按 playback speed 插值）
 * - 不在通知构建里读磁盘/解码位图（封面接进来时必须走内存缓存）
 */
class YieyuMediaNotificationProvider(
    private val context: Context,
) : MediaNotification.Provider {

    private val throttle = NotificationThrottle()
    private var cached: Notification? = null

    init {
        createChannel()
    }

    override fun createNotification(
        mediaSession: MediaSession,
        customLayout: ImmutableList<CommandButton>,
        actionFactory: MediaNotification.ActionFactory,
        onNotificationChangedCallback: MediaNotification.Provider.Callback,
    ): MediaNotification {
        val player = mediaSession.player
        val key = NotificationThrottle.Key(
            songId = player.currentMediaItem?.mediaId,
            isPlaying = player.isPlaying,
            isFavorite = false,
            hasPrevious = player.hasPreviousMediaItem(),
            hasNext = player.hasNextMediaItem(),
        )
        val notification = if (throttle.shouldRender(key)) {
            safeBuild(mediaSession, actionFactory).also { cached = it }
        } else {
            // 语义没变：直接复用上一次构建好的对象，避免重复构建开销
            cached ?: safeBuild(mediaSession, actionFactory).also { cached = it }
        }
        return MediaNotification(NOTIFICATION_ID, notification)
    }

    override fun handleCustomCommand(session: MediaSession, action: String, extras: Bundle): Boolean = false

    /**
     * 构建通知包一层：**抛异常也不能没有通知**。
     *
     * 之前 build() 里任何一处运行时错误（自绘布局资源、封面解码、NullPointer）都会让
     * media3 那次通知更新静默失败——表现正是"歌在放，通知栏里什么都没有"。
     * 现在降级成最小可用通知，并把异常记进 NotificationProbe，自检行能直接读出来。
     */
    private fun safeBuild(
        mediaSession: MediaSession,
        actionFactory: MediaNotification.ActionFactory,
    ): Notification = runCatching {
        build(mediaSession, actionFactory)
    }.onSuccess {
        NotificationProbe.noteBuilt()
    }.getOrElse { error ->
        NotificationProbe.noteError(error)
        fallback(mediaSession)
    }

    /** 兜底通知：只有标题和播放器动作，不碰 RemoteViews、不读封面 */
    private fun fallback(mediaSession: MediaSession): Notification {
        val metadata = mediaSession.player.currentMediaItem?.mediaMetadata
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(metadata?.title?.toString() ?: "正在播放")
            .setContentText(metadata?.artist?.toString() ?: "")
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setStyle(MediaStyleNotificationHelper.MediaStyle(mediaSession))
            .build()
    }

    private fun build(
        mediaSession: MediaSession,
        actionFactory: MediaNotification.ActionFactory,
    ): Notification {
        val player = mediaSession.player
        val metadata = player.currentMediaItem?.mediaMetadata

        val title = metadata?.title?.toString() ?: "未在播放"
        val artist = metadata?.artist?.toString()

        val toggleCommand = Player.COMMAND_PLAY_PAUSE

        val toggleIcon = if (player.isPlaying) {
            android.R.drawable.ic_media_pause
        } else {
            android.R.drawable.ic_media_play
        }

        val previous = actionFactory.createMediaAction(
            mediaSession,
            IconCompat.createWithResource(context, android.R.drawable.ic_media_previous),
            "上一首",
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        )
        val toggle = actionFactory.createMediaAction(
            mediaSession,
            IconCompat.createWithResource(context, toggleIcon),
            if (player.isPlaying) "暂停" else "播放",
            toggleCommand,
        )
        val next = actionFactory.createMediaAction(
            mediaSession,
            IconCompat.createWithResource(context, android.R.drawable.ic_media_next),
            "下一首",
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
        )

        val contentIntent: PendingIntent? = mediaSession.sessionActivity ?: context.packageManager
            .getLaunchIntentForPackage(context.packageName)
            ?.let { intent ->
                PendingIntent.getActivity(
                    context,
                    0,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(artist ?: "")
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)                 // 换歌不要每次响铃
            .setShowWhen(false)
            .addAction(previous)
            .addAction(toggle)
            .addAction(next)
        contentIntent?.let { builder.setContentIntent(it) }


        // 自绘版式：拿不到就退回标准 MediaStyle（宁可样式普通，也不能没有通知）
        val content = NotificationPaint.content(
            title = metadata?.title,
            artist = metadata?.artist,
            album = metadata?.albumTitle,
            isPlaying = player.isPlaying,
            positionMs = player.currentPosition,
            durationMs = player.duration,
        )
        var styled = false
        RemoteNotificationViews.build(context, player, content)?.let { (compact, expanded) ->
            builder.setCustomContentView(compact)
            builder.setCustomBigContentView(expanded)
            builder.setStyle(null)
            styled = true
        }
        if (!styled) {
            builder.setStyle(
                MediaStyleNotificationHelper.MediaStyle(mediaSession)
                    .setShowActionsInCompactView(0, 1, 2),
            )
        }
        return builder.build()

    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "播放控制",
            NotificationManager.IMPORTANCE_LOW,   // 不带提示音，避免换歌一直叮
        ).apply {
            description = "显示当前播放并控制播放/暂停"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "yieyu_playback"
        const val NOTIFICATION_ID = 1001
    }
}

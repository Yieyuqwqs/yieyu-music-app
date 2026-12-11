package com.yieyu.core.player.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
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
        val metadata = player.currentMediaItem?.mediaMetadata
        val key = NotificationThrottle.Key(
            songId = player.currentMediaItem?.mediaId,
            isPlaying = player.isPlaying,
            isFavorite = false,
            hasPrevious = player.hasPreviousMediaItem(),
            hasNext = player.hasNextMediaItem(),
            title = metadata?.title?.toString(),
            artist = metadata?.artist?.toString(),
            album = metadata?.albumTitle?.toString(),
            artworkHash = metadata?.artworkData?.contentHashCode() ?: 0,
            durationMs = player.duration.takeIf { it > 0L } ?: 0L,
            playWhenReady = player.playWhenReady,
        )
        val notification = if (throttle.needsRender(key) || cached == null) {
            val built = safeBuild(mediaSession, actionFactory)
            if (built != null) {
                // 构建成功才提交指纹并缓存；失败走 fallback 时不提交，
                // 下次同语义状态还会重试，不会永久停留在降级通知。
                throttle.commit(key)
                cached = built
                built
            } else {
                fallback(mediaSession)
            }
        } else {
            // 语义没变：直接复用上一次构建好的对象，避免重复构建开销
            cached ?: fallback(mediaSession)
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
    /** @return null 表示构建失败（调用方走 fallback 且不提交节流指纹） */
    private fun safeBuild(
        mediaSession: MediaSession,
        actionFactory: MediaNotification.ActionFactory,
    ): Notification? = runCatching {
        build(mediaSession, actionFactory)
    }.onSuccess {
        NotificationProbe.noteBuilt()
    }.onFailure { error ->
        NotificationProbe.noteError(error)
    }.getOrNull()

    /** 兜底通知：只有标题和播放器动作，不碰 RemoteViews、不读封面 */
    private fun fallback(mediaSession: MediaSession): Notification = runCatching {
        val metadata = mediaSession.player.currentMediaItem?.mediaMetadata
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(metadata?.title?.toString() ?: "正在播放")
            .setContentText(metadata?.artist?.toString() ?: "")
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setStyle(MediaStyleNotificationHelper.MediaStyle(mediaSession))
            .build()
    }.getOrElse {
        // fallback 再失败也不能把异常冒泡给 media3：最小可用通知兜底
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("正在播放")
            .setOnlyAlertOnce(true)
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

        // 缓冲中 isPlaying=false 但意图是播：图标按意图显示暂停
        val showPause = player.isPlaying || player.playWhenReady
        val toggleIcon = if (showPause) {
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
            if (showPause) "暂停" else "播放",
            toggleCommand,
        )
        val next = actionFactory.createMediaAction(
            mediaSession,
            IconCompat.createWithResource(context, android.R.drawable.ic_media_next),
            "下一首",
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
        )

        // sessionActivity 已带 open_player extra（PlaybackService 塞的）；
        // 兜底自建时同样带上，通知点击契约只有一个版本
        val contentIntent: PendingIntent? = mediaSession.sessionActivity ?: context.packageManager
            .getLaunchIntentForPackage(context.packageName)
            ?.let { intent ->
                intent.putExtra(PlaybackService.EXTRA_OPEN_PLAYER, true)
                intent.addFlags(
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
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
            // 自绘版式是白字，必须配深色底，否则浅色主题下不可见
            .setColor(0xFF1B2233.toInt())
            .setColorized(true)
        // 不可用动作不画死按钮；compact 索引按实际动作数算
        val actionIndices = mutableListOf<Int>()
        if (player.hasPreviousMediaItem()) {
            actionIndices += builder.mActions.size
            builder.addAction(previous)
        }
        actionIndices += builder.mActions.size
        builder.addAction(toggle)
        if (player.hasNextMediaItem()) {
            actionIndices += builder.mActions.size
            builder.addAction(next)
        }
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
                    .setShowActionsInCompactView(*actionIndices.toIntArray()),
            )
        }
        return builder.build()

    }

    private fun createChannel() {
        // 渠道被用户关成"无"时自愈重建一次：否则代码全对、通知永远不显示
        val healed = ChannelGuard.ensure(
            context = context,
            channelId = CHANNEL_ID,
            name = "播放控制",
            importance = NotificationManager.IMPORTANCE_LOW,   // 不带提示音，避免换歌一直叮
            description = "显示当前播放并控制播放/暂停",
        )
        if (healed) NotificationProbe.noteChannelReset()
    }

    companion object {
        // v2：旧渠道若被用户关成 NONE，同 ID 重建恢复原设置救不回来，只能迁新 ID 一次
        const val CHANNEL_ID = "yieyu_playback_v2"
        const val NOTIFICATION_ID = 1001
    }
}

package com.yieyu.core.player.service

import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.media3.common.Player
import androidx.media3.session.MediaButtonReceiver
import com.yieyu.core.player.R

/**
 * 自绘通知的两套版式（紧凑 / 展开）。
 *
 * ## 设计约束（不是风格偏好，是硬限制）
 * RemoteViews 在**系统进程**里 inflate：
 * - 只能用系统能识别的控件（这里全是 LinearLayout/TextView/ImageView/ImageButton/ProgressBar）
 * - 不能引用别的模块的资源 id，所以布局与文案都放在 core:player 自己这里
 * - 任何一次 inflate 失败都表现为"通知消失"或系统提示，所以这里**整体 try**，
 *   失败就返回 null，由调用方退回标准 MediaStyle —— 宁可样式普通，也不能没有通知
 *
 * ## 为什么不自己写 PendingIntent 的播控逻辑
 * media3 的 `MediaButtonReceiver.buildMediaButtonPendingIntent` 会把点击变成
 * 标准媒体按键事件，由 MediaSession 自己接住。自己造广播接收器就是重复实现它，
 * 而且容易在"通知被点击时进程已死"的情况下丢事件。
 */
object RemoteNotificationViews {

    private const val CORNER_DP = 8f
    private const val COVER_PX = 52

    /**
     * 构建两套版式。
     *
     * @return null 表示这套自绘不可用（资源缺失/inflate 异常），调用方应退回标准通知
     */
    fun build(
        context: Context,
        player: Player,
        content: NotificationPaint.Content,
    ): Pair<RemoteViews, RemoteViews>? = runCatching {
        val compact = RemoteViews(context.packageName, R.layout.yieyu_notification_compact)
        val expanded = RemoteViews(context.packageName, R.layout.yieyu_notification_expanded)

        bindTextAndArt(context, compact, player, content)
        bindTextAndArt(context, expanded, player, content)
        bindButtons(context, compact, player, withFavorite = false)
        bindButtons(context, expanded, player, withFavorite = true)
        bindProgress(expanded, content)
        compact to expanded
    }.onFailure { error ->
        // 自绘失败的现场要留证据：下次有人看到"通知样式突然变普通"，能查到原因
        PlaybackProbe.mark("通知自绘失败，已退回标准样式：" + error.javaClass.simpleName)
    }.getOrNull()

    private fun bindTextAndArt(
        context: Context,
        views: RemoteViews,
        player: Player,
        content: NotificationPaint.Content,
    ) {
        views.setTextViewText(R.id.yieyu_title, content.title)
        if (content.subtitle.isEmpty()) {
            views.setViewVisibility(R.id.yieyu_subtitle, View.GONE)
        } else {
            views.setViewVisibility(R.id.yieyu_subtitle, View.VISIBLE)
            views.setTextViewText(R.id.yieyu_subtitle, content.subtitle)
        }
        // 封面：目前没有 artwork 管线（metadata 里没有 artworkData），
        // 用"圆角占位"而不是留空白块——空白看起来像加载失败。
        views.setImageViewBitmap(R.id.yieyu_cover, roundedCover(artworkOf(player) ?: placeholderCover(context)))
    }

    private fun bindButtons(
        context: Context,
        views: RemoteViews,
        player: Player,
        withFavorite: Boolean,
    ) {
        val toggleIcon = if (player.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        views.setImageViewResource(R.id.yieyu_toggle, toggleIcon)
        views.setImageViewResource(R.id.yieyu_prev, android.R.drawable.ic_media_previous)
        views.setImageViewResource(R.id.yieyu_next, android.R.drawable.ic_media_next)

        views.setOnClickPendingIntent(R.id.yieyu_prev, mediaButton(context, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM))
        views.setOnClickPendingIntent(R.id.yieyu_toggle, mediaButton(context, Player.COMMAND_PLAY_PAUSE))
        views.setOnClickPendingIntent(R.id.yieyu_next, mediaButton(context, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))

        // 上一首/下一首不可用时就隐藏，避免点了没反应（比画成灰色更诚实）
        views.setViewVisibility(
            R.id.yieyu_prev,
            if (player.hasPreviousMediaItem()) View.VISIBLE else View.GONE,
        )
        views.setViewVisibility(
            R.id.yieyu_next,
            if (player.hasNextMediaItem()) View.VISIBLE else View.GONE,
        )

        if (withFavorite) {
            // 收藏还没接：**不画一个点了没反应的星星**，直接隐藏，等收藏同步落地再开
            views.setViewVisibility(R.id.yieyu_favorite, View.GONE)
        }
    }

    private fun bindProgress(views: RemoteViews, content: NotificationPaint.Content) {
        if (!content.hasProgress) {
            views.setViewVisibility(R.id.yieyu_progress, View.GONE)
            return
        }
        views.setViewVisibility(R.id.yieyu_progress, View.VISIBLE)
        views.setProgressBar(R.id.yieyu_progress, 100, content.progress, false)
    }

    private fun mediaButton(context: Context, command: Int): PendingIntent =
        MediaButtonReceiver.buildMediaButtonPendingIntent(context, command)

    /**
     * 取 artwork。目前播放链路没有把封面塞进 MediaMetadata，
     * 所以这里绝大多数时候返回 null；一旦 P4 把 artwork 管线接上，这里自动生效。
     */
    private fun artworkOf(player: Player): Bitmap? = runCatching {
        val data = player.currentMediaItem?.mediaMetadata?.artworkData ?: return@runCatching null
        if (data.isEmpty()) return@runCatching null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= COVER_PX) sample *= 2
        BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    /** 占位封面：深灰底 + 一个音符感的圆点，比空白更像"有东西" */
    private fun placeholderCover(context: Context): Bitmap {
        val size = dpToPx(context, COVER_PX.toFloat())
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2A3140.toInt() }
        canvas.drawRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), paint)
        paint.color = 0xFF6E7A91.toInt()
        canvas.drawCircle(size * 0.5f, size * 0.42f, size * 0.13f, paint)
        canvas.drawRect(size * 0.47f, size * 0.42f, size * 0.53f, size * 0.72f, paint)
        return bitmap
    }

    /** 圆角处理只在内存里做一次（规格要求），通知里不去碰磁盘 */
    private fun roundedCover(source: Bitmap): Bitmap {
        if (source.width <= 0 || source.height <= 0) return source
        val size = minOf(source.width, source.height)
        val square = if (source.width == source.height) source else
            Bitmap.createBitmap(source, (source.width - size) / 2, (source.height - size) / 2, size, size)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val radius = size * (CORNER_DP / COVER_PX)
        canvas.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), radius, radius, paint)
        paint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(square, 0f, 0f, paint)
        return out
    }

    private fun dpToPx(context: Context, dp: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        dp,
        context.resources.displayMetrics,
    ).toInt()
}

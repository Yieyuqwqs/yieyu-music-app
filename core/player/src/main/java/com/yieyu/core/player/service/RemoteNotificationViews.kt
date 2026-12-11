package com.yieyu.core.player.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.media3.common.Player
import com.yieyu.core.player.PlaybackProbe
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
 * ## 播控点击怎么走
 * RemoteViews 用不了 `NotificationCompat.Action`，只能塞 PendingIntent。
 * 这里发**显式广播**给 [NotificationActionReceiver]（exported=false），
 * 由它调 `MusicPlayer.toggle/next/previous`。
 * 曾经试过 media3 的媒体按键桥，但那是库内部 API，版本一变就编译不过（CI #462 就是这么红的），
 * 换成 Android 自带的显式广播后，只依赖稳定接口。

 */
object RemoteNotificationViews {

    private const val CORNER_DP = 8f
    private const val COVER_PX = 52

    // 三个按钮各自的 requestCode：共用一个会让后建的 PendingIntent 覆盖前面的，
    // 表现是"点上一首却暂停了"。这个坑在别的项目上很常见，这里一次写死。
    private const val REQUEST_PREVIOUS = 101
    private const val REQUEST_TOGGLE = 102
    private const val REQUEST_NEXT = 103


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

        // 封面只解码+圆角一次，两套版式共用（此前各解一遍，主线程双倍开销）
        val cover = roundedCover(artworkOf(context, player) ?: placeholderCover(context))
        bindTextAndArt(compact, content, cover)
        bindTextAndArt(expanded, content, cover)
        bindButtons(context, compact, player, withFavorite = false)
        bindButtons(context, expanded, player, withFavorite = true)
        bindProgress(expanded, content)
        compact to expanded
    }.onFailure { error ->
        // 自绘失败的现场要留证据：下次有人看到"通知样式突然变普通"，能查到原因
        PlaybackProbe.mark("通知自绘失败，已退回标准样式：" + error.javaClass.simpleName)
    }.getOrNull()

    private fun bindTextAndArt(
        views: RemoteViews,
        content: NotificationPaint.Content,
        cover: Bitmap,
    ) {
        views.setTextViewText(R.id.yieyu_title, content.title)
        if (content.subtitle.isEmpty()) {
            views.setViewVisibility(R.id.yieyu_subtitle, View.GONE)
        } else {
            views.setViewVisibility(R.id.yieyu_subtitle, View.VISIBLE)
            views.setTextViewText(R.id.yieyu_subtitle, content.subtitle)
        }
        // 封面：命中 ArtworkCache 时 metadata 里有 artworkData，直接出真图；
        // 没命中（新歌第一次播）用"圆角占位"而不是留空白块——空白看起来像加载失败。
        views.setImageViewBitmap(R.id.yieyu_cover, cover)
    }

    private fun bindButtons(
        context: Context,
        views: RemoteViews,
        player: Player,
        withFavorite: Boolean,
    ) {
        val toggleIcon = if (player.isPlaying || player.playWhenReady) {
            android.R.drawable.ic_media_pause
        } else {
            android.R.drawable.ic_media_play
        }
        views.setImageViewResource(R.id.yieyu_toggle, toggleIcon)
        views.setImageViewResource(R.id.yieyu_prev, android.R.drawable.ic_media_previous)
        views.setImageViewResource(R.id.yieyu_next, android.R.drawable.ic_media_next)

        views.setOnClickPendingIntent(
            R.id.yieyu_prev,
            action(context, NotificationActionReceiver.ACTION_PREVIOUS, REQUEST_PREVIOUS),
        )
        views.setOnClickPendingIntent(
            R.id.yieyu_toggle,
            action(context, NotificationActionReceiver.ACTION_TOGGLE, REQUEST_TOGGLE),
        )
        views.setOnClickPendingIntent(
            R.id.yieyu_next,
            action(context, NotificationActionReceiver.ACTION_NEXT, REQUEST_NEXT),
        )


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
        // RemoteViews 进度条不会被系统插值，构建时写多少就冻结多少；
        // 没有定时刷新源时宁可隐藏，也不显示假进度。
        views.setViewVisibility(R.id.yieyu_progress, View.GONE)
    }

    /**
     * 点击 → 显式广播 → [NotificationActionReceiver]。
     *
     * 为什么不用 media3 的媒体按键桥：那是库内部 API，这次升级就是因为它的签名
     * 对不上而编译失败（media3 的"按键桥"内部 API 在 1.4.x 已换名/移除）。显式广播只依赖
     * Android 自己的 API，永远能编过，行为也一眼看得懂。
     *
     * requestCode 必须各用各的：PendingIntent 的复用规则是
     * (action, requestCode, Intent 的 filterEquals)，三个按钮若共用一个 requestCode，
     * 后创建的那个会把前面的"覆盖"掉——表现是"点上一首却暂停了"。
     */
    private fun action(context: Context, action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }


    /**
     * 取 artwork：播放链路在建 MediaItem 时命中 ArtworkCache 就会把字节塞进
     * MediaMetadata.artworkData，这里自动出真图；没命中就退回占位图。
     */
    private fun artworkOf(context: Context, player: Player): Bitmap? = runCatching {
        val data = player.currentMediaItem?.mediaMetadata?.artworkData ?: return@runCatching null
        if (data.isEmpty()) return@runCatching null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        // 目标是 52dp 不是 52px；宽高都约束，窄高图也不能解出大位图塞进 RemoteViews
        val targetPx = dpToPx(context, COVER_PX.toFloat()).coerceAtLeast(COVER_PX)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetPx &&
            bounds.outHeight / (sample * 2) >= targetPx
        ) {
            sample *= 2
        }
        // 任一边仍超大（如 48x4000）继续采样到长边受控
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > targetPx * 4) sample *= 2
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

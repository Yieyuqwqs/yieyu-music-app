package com.yieyu.core.player.service

/**
 * 通知上要显示的内容：**纯计算**，不碰 Android 类。
 *
 * ## 为什么要单独抽出来
 * 通知文案的错误不会让 App 崩，只会让人看到"未在播放 / 空副标题 / 进度 0%"这种
 * 说不出所以然的界面，而 RemoteViews 又没法在纯 JVM 里测。
 * 所以把"该显示什么"和"怎么画"分开：这里可以在单测里把边界全打一遍，
 * 画的部分只负责把结果塞进控件。
 */
object NotificationPaint {

    /** 通知上要显示的四个文本/数值 */
    data class Content(
        val title: String,
        val subtitle: String,
        val isPlaying: Boolean,
        /** 0..100；时长未知时为 0 */
        val progress: Int,
        val hasProgress: Boolean,
    )

    const val UNKNOWN_TITLE = "未在播放"

    /**
     * 副标题：`歌手 · 专辑`，缺哪个就少哪个，都没有就空串。
     *
     * 为什么不用 "-" 占位：中文界面里孤零零一个破折号比留白更难看，
     * 而且空串会让 RemoteViews 那行自动塌陷，正好符合紧凑态的需求。
     */
    fun subtitle(artist: CharSequence?, album: CharSequence?): String {
        val a = artist?.toString()?.trim().orEmpty()
        val b = album?.toString()?.trim().orEmpty()
        return when {
            a.isEmpty() && b.isEmpty() -> ""
            a.isEmpty() -> b
            b.isEmpty() -> a
            else -> a + " · " + b
        }
    }

    /**
     * 进度百分比。
     *
     * 三个边界必须挡住，否则通知上会出现负数或超过 100% 的进度条
     * （media3 的 `C.TIME_UNSET` 是 Long.MIN_VALUE，直接除会算出天文数字）：
     * 1. 时长 <= 0：视为未知，返回 0 且 `hasProgress = false`
     * 2. 进度为负：夹到 0
     * 3. 进度超过时长：夹到 100
     */
    fun progressPercent(positionMs: Long, durationMs: Long): Int {
        if (durationMs <= 0L) return 0
        if (positionMs <= 0L) return 0
        if (positionMs >= durationMs) return 100
        return ((positionMs * 100.0) / durationMs).toInt().coerceIn(0, 100)
    }

    fun content(
        title: CharSequence?,
        artist: CharSequence?,
        album: CharSequence?,
        isPlaying: Boolean,
        positionMs: Long,
        durationMs: Long,
    ): Content {
        val cleanTitle = title?.toString()?.trim().orEmpty()
        return Content(
            title = cleanTitle.ifEmpty { UNKNOWN_TITLE },
            subtitle = subtitle(artist, album),
            isPlaying = isPlaying,
            progress = progressPercent(positionMs, durationMs),
            hasProgress = durationMs > 0L,
        )
    }
}

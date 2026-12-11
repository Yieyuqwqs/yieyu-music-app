package com.yieyu.core.domain.util

/**
 * 逐字歌词的时间插值（纯函数，可单测）。
 *
 * 上色不是整字跳变：一个字块按已唱比例逐字符渐亮，
 * 每个字符有自己的 0..1 进度，渲染层按进度在暗/亮色之间插值。
 */
object LyricTiming {

    /** 字块结束时间：duration 为 0 时用下一字开始兜底，末字给 600ms */
    fun wordEndMs(startMs: Long, durationMs: Long, nextStartMs: Long?): Long = when {
        durationMs > 0L -> startMs + durationMs
        nextStartMs != null && nextStartMs > startMs -> nextStartMs
        else -> startMs + FALLBACK_WORD_MS
    }

    /** 字块整体进度 0..1 */
    fun wordProgress(positionMs: Long, startMs: Long, endMs: Long): Float = when {
        positionMs <= startMs -> 0f
        endMs <= startMs -> 1f
        else -> ((positionMs - startMs).toFloat() / (endMs - startMs)).coerceIn(0f, 1f)
    }

    /**
     * 第 [charIndex] 个字符（共 [charCount] 个）的点亮进度 0..1。
     * 字块进度均匀摊到每个字符上，字符之间是连续的，不是整字一跳。
     */
    fun charProgress(wordProgress: Float, charIndex: Int, charCount: Int): Float {
        if (charCount <= 0) return wordProgress.coerceIn(0f, 1f)
        return (wordProgress.coerceIn(0f, 1f) * charCount - charIndex).coerceIn(0f, 1f)
    }

    /** 间奏判定：距下一行还有这么久、且当前行已唱完，就该显示呼吸点 */
    fun isInterlude(
        positionMs: Long,
        currentLineEndMs: Long?,
        nextLineStartMs: Long?,
        thresholdMs: Long = INTERLUDE_THRESHOLD_MS,
    ): Boolean {
        if (nextLineStartMs == null) return false
        val gapStart = currentLineEndMs ?: return nextLineStartMs - positionMs > thresholdMs
        return positionMs >= gapStart && nextLineStartMs - positionMs > thresholdMs
    }

    /**
     * 景深模糊半径（dp）：Apple Music 式焦点梯度。
     *
     * 旧曲线 max×(1-(1-falloff)^d) 在默认 max=12/falloff=0.45 下
     * 邻行就 5.4dp、d2=8.4、d3=10，梯度全挤在重糊区，整片糊在一起；
     * 且渲染层只给 d<=3 真模糊，d>=4 突然变清晰，梯度是断的。
     * 新曲线按距离分档占 [maxDp] 的比例（默认 max=10 时）：
     * d1=2.8dp（明显虚化但可辨）、d2=5.5、d3=8、d>=4=10 封顶。
     * [falloff] 仍可调：以默认 0.45 为基准缩放分档比例，
     * 调大邻行糊得更快、调小梯度更缓，d>=4 始终封顶 maxDp。
     * 当前行恒 0。输入全部钳制，NaN 回退到无模糊/默认衰减。
     */
    fun depthBlurRadiusDp(distance: Int, maxDp: Float, falloff: Float): Float {
        if (distance <= 0) return 0f
        val max = if (maxDp.isFinite()) maxDp.coerceAtLeast(0f) else 0f
        if (max == 0f) return 0f
        val f = if (falloff.isFinite()) {
            falloff.coerceIn(MIN_DEPTH_BLUR_FALLOFF, 1f)
        } else {
            DEFAULT_DEPTH_BLUR_FALLOFF
        }
        val baseRatio = when (distance) {
            1 -> 0.28f
            2 -> 0.55f
            3 -> 0.80f
            else -> 1f
        }
        // falloff=0.45 时 exponent=1，分档比例原样生效
        val exponent = (f / DEFAULT_DEPTH_BLUR_FALLOFF).toDouble()
        val ratio = 1f - Math.pow((1f - baseRatio).toDouble(), exponent).toFloat()
        return (max * ratio).coerceIn(0f, max)
    }

    /**
     * 焦点梯度透明度：当前行 1，邻行 0.5，d2=0.35，d>=3 封底 0.25。
     * 与模糊分档同一梯度，渲染层（沉浸歌词/歌词窗）共用，避免两处各写一份。
     */
    fun depthAlpha(distance: Int): Float = when {
        distance <= 0 -> 1f
        distance == 1 -> 0.5f
        distance == 2 -> 0.35f
        else -> 0.25f
    }

    const val DEFAULT_DEPTH_BLUR_FALLOFF = 0.45f
    const val MIN_DEPTH_BLUR_FALLOFF = 0.1f

    const val FALLBACK_WORD_MS = 600L
    const val INTERLUDE_THRESHOLD_MS = 5_000L
}

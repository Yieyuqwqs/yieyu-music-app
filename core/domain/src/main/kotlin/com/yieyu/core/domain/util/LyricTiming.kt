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
     * 景深模糊半径（dp）：当前行 0（清晰），非当前行按行距饱和递增到 [maxDp]。
     *
     * 半径 = maxDp × (1 − (1−falloff)^distance)：邻行轻糊、远行重糊但封顶，
     * 不会远到糊成一团。输入全部钳制，NaN 回退到无模糊/默认衰减。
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
        val ratio = 1f - Math.pow((1f - f).toDouble(), distance.toDouble()).toFloat()
        return (max * ratio).coerceIn(0f, max)
    }

    const val DEFAULT_DEPTH_BLUR_FALLOFF = 0.45f
    const val MIN_DEPTH_BLUR_FALLOFF = 0.1f

    const val FALLBACK_WORD_MS = 600L
    const val INTERLUDE_THRESHOLD_MS = 5_000L
}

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
     * 逐字羽化进度 0..1：把字符的线性点亮进度按羽化宽度柔化。
     *
     * [widthFraction] 0 = 原样线性（硬边）；1 = 全 smoothstep 羽化
     * （两端渐入渐出、中段顺滑），中间值按比例混合。
     * 端点恒定：进度 0 恒 0、1 恒 1——羽化只柔化边缘，
     * 不预亮未唱字、也不让唱完的字差一口气。输入全部钳制，
     * NaN 回退 0（无进度/无羽化）。
     */
    fun featherProgress(charProgress: Float, widthFraction: Float): Float {
        val p = charProgress.finiteOr(0f).coerceIn(0f, 1f)
        val w = widthFraction.finiteOr(0f).coerceIn(0f, 1f)
        val eased = p * p * (3f - 2f * p)
        return (p + (eased - p) * w).coerceIn(0f, 1f)
    }

    /**
     * 景深模糊半径（dp）：Apple Music 式焦点梯度。
     *
     * 旧曲线 max×(1-(1-falloff)^d) 在默认 max=12/falloff=0.45 下
     * 邻行就 5.4dp、d2=8.4、d3=10，梯度全挤在重糊区，整片糊在一起；
     * 且渲染层只给 d<=3 真模糊，d>=4 突然变清晰，梯度是断的。
     * 梯度锚点按「距离 / [distanceLines]」的相对位置定义：
     * 1/4 处占 max 的 0.28、1/2 处 0.55、3/4 处 0.80、达到
     * [distanceLines] 封顶 max，锚点间 smoothstep 平滑过渡。
     * 默认 distanceLines=4 时与旧分档逐点一致（max=10：
     * d1=2.8dp 明显虚化但可辨、d2=5.5、d3=8、d>=4=10）；
     * 调小封顶更早到顶、调大梯度铺得更开，封顶点恒为 distanceLines。
     * [falloff] 仍可调：以默认 0.45 为基准缩放梯度比例，
     * 调大邻行糊得更快、调小梯度更缓，封顶不受影响。
     * 当前行恒 0。输入全部钳制，NaN 回退到无模糊/默认衰减。
     */
    fun depthBlurRadiusDp(
        distance: Int,
        maxDp: Float,
        falloff: Float,
        distanceLines: Int = DEFAULT_DEPTH_BLUR_DISTANCE_LINES,
    ): Float {
        if (distance <= 0) return 0f
        val max = maxDp.finiteOr(0f).coerceAtLeast(0f)
        if (max == 0f) return 0f
        val f = falloff.finiteOr(DEFAULT_DEPTH_BLUR_FALLOFF)
            .coerceIn(MIN_DEPTH_BLUR_FALLOFF, 1f)
        val cap = distanceLines.coerceAtLeast(1)
        val baseRatio = depthBlurBaseRatio(distance.toFloat() / cap)
        // falloff=0.45 时 exponent=1，锚点比例原样生效
        val exponent = (f / DEFAULT_DEPTH_BLUR_FALLOFF).toDouble()
        val ratio = 1f - Math.pow((1f - baseRatio).toDouble(), exponent).toFloat()
        return (max * ratio).coerceIn(0f, max)
    }

    /**
     * 梯度锚点表（相对距离 -> 占 max 比例），段间 smoothstep 插值：
     * 锚点上取值精确、段内单调平滑，相对距离 >=1 恒封顶 1。
     */
    private fun depthBlurBaseRatio(relativeDistance: Float): Float {
        val t = relativeDistance.coerceIn(0f, 1f)
        val segment = DEPTH_BLUR_ANCHORS.zipWithNext()
            .first { (_, to) -> t <= to.first }
        val (fromT, fromRatio) = segment.first
        val (toT, toRatio) = segment.second
        val local = ((t - fromT) / (toT - fromT)).coerceIn(0f, 1f)
        val eased = local * local * (3f - 2f * local)
        return fromRatio + (toRatio - fromRatio) * eased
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

    /** 模糊封顶行距默认值，与 ThemeSettings.lyricBlurDistanceLines 起始值一致 */
    const val DEFAULT_DEPTH_BLUR_DISTANCE_LINES = 4

    private val DEPTH_BLUR_ANCHORS = listOf(
        0f to 0f,
        0.25f to 0.28f,
        0.5f to 0.55f,
        0.75f to 0.80f,
        1f to 1f,
    )

    const val FALLBACK_WORD_MS = 600L
    const val INTERLUDE_THRESHOLD_MS = 5_000L
}

private fun Float.finiteOr(fallback: Float): Float = takeIf { it.isFinite() } ?: fallback

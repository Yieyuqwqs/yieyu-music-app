package com.yieyu.feature.player

/** 播放页纵向布局规格（dp）：0.618 软锚点 + 人体工程学。 */
internal object PlayerLayoutSpec {
    /** 顶栏：48 按钮 + 6 顶部内边距 */
    const val TOP_BAR_DP = 54f

    /** 歌名 32 + 间隔 2 + 歌手 22 + 间隔 4 */
    const val TITLE_BLOCK_DP = 60f

    /** 进度区：48 热区滑杆 + 14 时间行（拖动气泡 overlay 不占高） */
    const val PROGRESS_DP = 62f

    /** 主控制行高 = 播放键直径 */
    const val MAIN_ROW_DP = 72f

    /** 次控制行高：触控下限 48，不再多占 */
    const val SECONDARY_ROW_DP = 48f

    /** 底部呼吸间隔 */
    const val BOTTOM_GAP_DP = 4f

    /** 封面页底部操作区总高（不含自适应状态槽） */
    const val BOTTOM_CONTROLS_DP =
        PROGRESS_DP + MAIN_ROW_DP + SECONDARY_ROW_DP + BOTTOM_GAP_DP
}

/** 一次布局分配的结果，全部 dp；[coverCenterY]/[titleTopY] 供锚点校验 */
internal data class PlayerLayoutMetrics(
    val coverDiameterDp: Float,
    val coverTopGapDp: Float,
    val coverTitleGapDp: Float,
    val lyricWindowHeightDp: Float,
    val spectrumHeightDp: Float,
    val statusSlotHeightDp: Float,
    val lyricsControlsBottomGapDp: Float,
    val coverCenterYDp: Float,
    val titleTopYDp: Float,
)

/** 按内容区宽高（已扣状态栏/导航栏内边距）分配纵向空间。连续函数、无档位跳变：尺寸变化时各元素平滑伸缩。 */
internal fun playerLayoutMetrics(
    widthDp: Float,
    heightDp: Float,
): PlayerLayoutMetrics {
    // 首帧未测量（0）或极矮屏时按常见竖屏估算，实测后即修正；
    // 封面区在 UI 层还会按实际约束再钳一遍，永不溢出成椭圆
    val width = widthDp.coerceAtLeast(320f)
    val height = heightDp.coerceAtLeast(640f)

    val spectrum = (height * 0.028f).coerceIn(18f, 24f)
    // 状态槽平时多为空：高屏留一点呼吸，矮屏收至 0，
    // 真有错误/状态时槽体自行长高（只在那一刻移位）
    val status = ((height - 720f) / 8f).coerceIn(0f, 16f)
    // 歌词窗下限抬到能完整放下当前行+邻行：旧 60~84dp 在常见屏只剩一两行、
    // 邻行还被景深压暗，夜雨真机报看不到歌词；多占的高度从呼吸间隙里出，黑胶不缩
    val lyricBase = (height * 0.12f).coerceIn(72f, 104f)

    val fixed = PlayerLayoutSpec.TOP_BAR_DP +
        PlayerLayoutSpec.TITLE_BLOCK_DP +
        lyricBase + spectrum + status +
        PlayerLayoutSpec.BOTTOM_CONTROLS_DP
    val flexible = height - fixed

    // 黑胶：屏宽约 85%（左右留白对称），同时不超内容宽与屏高 40%
    val coverTarget = minOf(width * 0.85f, width - 32f, height * 0.40f)
    // 间隙至少留 12 给呼吸；不够就缩黑胶，操作区不让步
    val cover = minOf(coverTarget, flexible - 12f).coerceAtLeast(96f)

    // 富余先长歌词窗（封顶 +56），余下才是呼吸间隙
    val rawGaps = (flexible - cover).coerceAtLeast(0f)
    val lyricExtra = (rawGaps - 110f).coerceIn(0f, 56f)
    val gaps = rawGaps - lyricExtra
    val titleGap = (gaps * 0.36f).coerceAtMost(24f)
    val topGap = gaps - titleGap

    val coverTop = PlayerLayoutSpec.TOP_BAR_DP + topGap
    return PlayerLayoutMetrics(
        coverDiameterDp = cover,
        coverTopGapDp = topGap,
        coverTitleGapDp = titleGap,
        lyricWindowHeightDp = lyricBase + lyricExtra,
        spectrumHeightDp = spectrum,
        statusSlotHeightDp = status,
        // 歌词页操作区抬高到与封面页进度/主控制同一高度：
        // 翻页时按钮不跳位，且离开屏幕底边进拇指自然区
        lyricsControlsBottomGapDp = (height * 0.062f).coerceIn(36f, 52f),
        coverCenterYDp = coverTop + cover / 2f,
        titleTopYDp = coverTop + cover + titleGap,
    )
}

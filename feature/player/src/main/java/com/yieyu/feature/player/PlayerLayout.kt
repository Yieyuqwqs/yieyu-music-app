package com.yieyu.feature.player

/**
 * 播放页纵向布局规格（dp）：0.618 软锚点 + 人体工程学。
 *
 * 构图口径（夜雨拍板预览）：上部约 61.8% 是视觉区（黑胶/歌词），
 * 下部约 38.2% 是操作区；0.618 只作软锚点微调，不硬套——
 * 黑胶直径按屏宽取约 85%、中心落在屏高约 34%，歌名落在约
 * 57% 处进入操作区。歌词页当前行仍在屏幕 50% 正中心，不服从
 * 0.618（见 ImmersiveLyrics 的居中策略，与本文件无关）。
 *
 * 人体工程学硬下限不被比例压缩：进度热区 48、主控制行 72
 * （播放键 72/切歌 56）、次控制行 48、顶栏按钮 48。屏高不够时
 * 按优先级让步：先收呼吸间隙与状态槽，再缩歌词窗/频谱，最后
 * 缩黑胶直径；操作区高度永远不动，高频操作始终留在下部拇指区。
 * 屏高富余（平板/折叠屏）时富余先长歌词窗，再放大呼吸间隙，
 * 黑胶不无限变大。
 *
 * 这里只算尺寸，不碰播放/解析/拉流底层；纯函数单测钉住锚点。
 */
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

/**
 * 按内容区宽高（已扣状态栏/导航栏内边距）分配纵向空间。
 * 连续函数、无档位跳变：尺寸变化时各元素平滑伸缩。
 */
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
    val lyricBase = (height * 0.10f).coerceIn(60f, 84f)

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

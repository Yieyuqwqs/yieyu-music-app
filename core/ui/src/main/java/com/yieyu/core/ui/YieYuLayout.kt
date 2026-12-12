package com.yieyu.core.ui

import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 全 App 布局令牌：0.618 软锚点 + 人体工程学，唯一出处。
 *
 * 口径（夜雨拍板）：0.618 管构图，不管按钮——
 * - 纵向分区：上部约 61.8% 视觉区（封面/签名/问候/内容），
 *   下部约 38.2% 操作区（高频操作落拇指自然区）；
 * - 底部面板展开高度约屏高 61.8%，上方仍露出背景上下文，
 *   把手与主要操作都在拇指区；内容再多在面板内滚动；
 * - 间距走近似斐波那契节奏（8/13/21/34，相邻约 1.618 倍），
 *   不写 25.888dp 这类假精确；
 * - 触控尺寸是硬下限：普通按钮/行至少 48dp，比例永远不许
 *   把热区压到 48 以下；播放键等主操作更大（见播放页规格）。
 *
 * 例外：歌词当前行在屏幕 50% 正中心，不服从 0.618——上下句
 * 上下文对称、羽化距离一致、滚动最短（ImmersiveLyrics 居中策略）。
 * 列表页（设置/资料库）不硬切 61.8% 截断内容，只统一间距节奏、
 * 行高与面板高度；封面直径按屏宽定，不按 0.618 缩小。
 */
object YieYuLayout {
    /** 视觉区占比（软锚点，允许 ±0.04 微调） */
    const val VISUAL_FRACTION = 0.618f

    /** 操作区占比 */
    const val CONTROL_FRACTION = 0.382f

    /** 底部面板展开高度占屏高比例 */
    const val SHEET_FRACTION = VISUAL_FRACTION

    /** 触控热区硬下限 */
    val minTouchTarget: Dp = 48.dp

    /** 列表页水平边距（播放页沉浸式 16dp 为例外） */
    val pagePadding: Dp = 20.dp

    /** 间距节奏：相邻约 1.618 倍 */
    val spaceXs: Dp = 8.dp
    val spaceSm: Dp = 13.dp
    val spaceMd: Dp = 21.dp
    val spaceLg: Dp = 34.dp

    /** 设置/列表行最小高（拇指友好，> 触控下限） */
    val rowMinHeight: Dp = 56.dp

    /** 面板最大高（dp 输入版，纯函数可测）：屏高 61.8%，矮屏不低于 320 */
    fun sheetMaxHeightDp(screenHeightDp: Float): Float =
        (screenHeightDp * SHEET_FRACTION).coerceAtLeast(320f)

    /**
     * 首页签名/问候头高：随屏高伸缩的软锚点，
     * 850dp 屏约 172dp（含 48dp 推荐行热区），矮屏收、高屏封顶。
     */
    fun heroHeaderHeightDp(screenHeightDp: Float): Float =
        (screenHeightDp * 0.202f).coerceIn(148f, 192f)
}

/** 底部面板统一高度上限：屏高约 61.8%，内容在面板内滚动 */
@Composable
fun Modifier.goldenSheetHeight(): Modifier {
    val screenHeightDp = LocalConfiguration.current.screenHeightDp.toFloat()
    return heightIn(max = YieYuLayout.sheetMaxHeightDp(screenHeightDp).dp)
}

/** 首页头高（签名+问候）：软锚点随屏高伸缩，高度恒定不抖 */
@Composable
fun rememberHeroHeaderHeight(): Dp {
    val screenHeightDp = LocalConfiguration.current.screenHeightDp.toFloat()
    return YieYuLayout.heroHeaderHeightDp(screenHeightDp).dp
}

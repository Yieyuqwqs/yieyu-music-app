package com.yieyu.core.domain.lyric

import com.yieyu.core.domain.model.LyricAnchorBasis
import kotlin.math.abs

/**
 * 歌词锚点纯数学（沉浸歌词 / 播放页歌词窗共用锚点列的唯一口径）。
 *
 * 三不变量：
 * 1. 视觉连续——行位置 = 目标 + 残差 + browse。换行时残差 =
 *    旧位置 - 新目标（[lyricResidualAfterFollowPx]），残差 tween
 *    回 0 即落新目标；行高/锚点修正时目标平移、残差不动，
 *    位置与终点同移不重启 tween；浏览回位先补偿 browse
 *    （[lyricBrowseReturnCompensationPx]）再单段 tween 回 0，
 *    不出现跟随更新 + browse 回位两段运动叠加的回跳。
 * 2. 锚点落点 = 原文行中心（[lyricCenterInBlockPx]，整块中心
 *    为设置选项）：偏移 = 锚点 - (跟随行顶 + 原文中心在块内偏移)。
 * 3. 行高恒定由渲染层量高占位保证，数学侧只按实测高累加 tops。
 */

/** 每行顶边累加：tops[i] = Σ(行高 + 行距)（i 之前全部行） */
fun lyricLineTopsPx(heightsPx: List<Float>, itemSpacingPx: Float): FloatArray {
    val tops = FloatArray(heightsPx.size)
    var acc = 0f
    heightsPx.forEachIndexed { index, height ->
        tops[index] = acc
        acc += height + itemSpacingPx
    }
    return tops
}

/**
 * 锚点对齐点在行块内的偏移：原文中心口径认行内容上报的原文
 * 子块中心，未上报（未入窗/原词关）与整块口径回退整块中心。
 */
fun lyricCenterInBlockPx(
    basis: LyricAnchorBasis,
    blockHeightPx: Float,
    originalCenterPx: Float?,
): Float = when {
    basis == LyricAnchorBasis.ORIGINAL_CENTER && originalCenterPx != null ->
        originalCenterPx
    else -> blockHeightPx / 2f
}

/**
 * 整列锚点偏移：锚点 - (跟随行顶 + 对齐点块内偏移)，rint 整像素。
 * 每行目标 = tops[i] + 本偏移，对齐点构造上恰在锚点。
 */
fun lyricAnchorOffsetPx(
    anchorPx: Float,
    followTopPx: Float,
    centerInBlockPx: Float,
): Float = Math.rint(
    (anchorPx - (followTopPx + centerInBlockPx)).toDouble(),
).toFloat()

/** ripple 延迟：距当前行越远越晚出发，封顶 5 步不拖沓 */
fun lyricRippleDelayMs(
    distance: Int,
    staggerDelayMs: Int,
    enabled: Boolean,
): Long = when {
    enabled -> minOf(abs(distance), LYRIC_RIPPLE_MAX_STEPS) *
        staggerDelayMs.coerceAtLeast(0).toLong()
    else -> 0L
}

/** 行视觉位置：目标 + 残差 + browse，三者各管一段运动不打架 */
fun lyricLinePositionPx(
    targetPx: Float,
    residualPx: Float,
    browsePx: Float,
): Float = targetPx + residualPx + browsePx

/**
 * 换行残差初值：旧位置 - 新目标。位置在换行瞬间连续，
 * 残差 tween 回 0 即自然落到新目标（带 ripple 延迟）。
 */
fun lyricResidualAfterFollowPx(
    previousPositionPx: Float,
    newTargetPx: Float,
): Float = previousPositionPx - newTargetPx

/**
 * 浏览回位补偿：跟随行从冻结行追上最新当前行时锚点偏移由
 * 旧变新，先把差额补进 browse（browse += 旧 - 新），视觉位置
 * 纹丝不动，之后只剩 browse 一段 tween 回 0——单段运动，
 * 不再是行列动画与 browse 回位叠加的回跳。
 */
fun lyricBrowseReturnCompensationPx(
    oldAnchorOffsetPx: Float,
    newAnchorOffsetPx: Float,
): Float = oldAnchorOffsetPx - newAnchorOffsetPx

/** ripple 延迟封顶步数（锚点列程序滚动时长估算共用） */
const val LYRIC_RIPPLE_MAX_STEPS = 5

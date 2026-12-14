package com.yieyu.core.domain.lyric

import com.yieyu.core.domain.model.LyricAnchorBasis
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 歌词锚点三不变量的纯数学（沉浸/歌词窗共用锚点列）：
 * 1. 视觉连续：浏览回位补偿后位置不变、只剩单段 browse tween；
 *    行高/锚点修正只平移位置与终点，残差（tween）不重启；
 * 2. 锚点落点 = 原文行中心（整块中心为可选项）；
 * 3. 行高恒定由渲染层量高占位保证，数学侧只认 tops 累加。
 */
class LyricAnchorMathTest {

    @Test
    fun browseReturnCompensation_keepsVisualPositionThenSingleTweenToZero() {
        // 浏览中：跟随行冻结在旧锚点偏移，手指把整列拖开 browse
        val browse = 137f
        val oldAnchorOffset = -420f
        // 停稳回位：跟随行追上新当前行，锚点偏移换成新值
        val newAnchorOffset = -588f
        val lineTop = 900f
        val before = lyricLinePositionPx(
            targetPx = lineTop + oldAnchorOffset,
            residualPx = 0f,
            browsePx = browse,
        )
        // 补偿 browse += old - new 后、tween 出发前，视觉位置纹丝不动
        val compensated = browse +
            lyricBrowseReturnCompensationPx(oldAnchorOffset, newAnchorOffset)
        val afterCompensation = lyricLinePositionPx(
            targetPx = lineTop + newAnchorOffset,
            residualPx = 0f,
            browsePx = compensated,
        )
        assertEquals(before, afterCompensation, 0.001f)
        // 之后只有 browse 一段 tween 回 0，终点即新锚点落点，无第二段运动
        val settled = lyricLinePositionPx(
            targetPx = lineTop + newAnchorOffset,
            residualPx = 0f,
            browsePx = 0f,
        )
        assertEquals(lineTop + newAnchorOffset, settled, 0.001f)
        assertEquals(168f, lyricBrowseReturnCompensationPx(-420f, -588f), 0.001f)
        assertEquals(0f, lyricBrowseReturnCompensationPx(-420f, -420f), 0.001f)
    }

    @Test
    fun residualAfterFollow_keepsPositionContinuous() {
        // 换行瞬间：旧位置 = 旧目标 + 旧残差；新残差 = 旧位置 - 新目标，
        // 位置连续、残差 tween 回 0 即落新目标，中途不跳不回弹
        val previousPosition = 512f
        val newTarget = 444f
        val residual = lyricResidualAfterFollowPx(previousPosition, newTarget)
        assertEquals(68f, residual, 0.001f)
        assertEquals(
            previousPosition,
            lyricLinePositionPx(newTarget, residual, browsePx = 0f),
            0.001f,
        )
        assertEquals(
            newTarget,
            lyricLinePositionPx(newTarget, residualPx = 0f, browsePx = 0f),
            0.001f,
        )
    }

    @Test
    fun targetCorrection_translatesPositionAndEndpointResidualUntouched() {
        // 行高实测修正/原文中心上报：目标平移 delta，残差不变——
        // 当前视觉位置与 tween 终点同移 delta，不重启 tween、不回跳
        val target = 600f
        val residual = 42f
        val delta = -18f
        val before = lyricLinePositionPx(target, residual, browsePx = 0f)
        val after = lyricLinePositionPx(target + delta, residual, browsePx = 0f)
        assertEquals(delta, after - before, 0.001f)
        assertEquals(
            delta,
            lyricLinePositionPx(target + delta, 0f, 0f) -
                lyricLinePositionPx(target, 0f, 0f),
            0.001f,
        )
    }

    @Test
    fun anchorOffset_originalCenterLandsOnAnchorNotBlockCenter() {
        // 整块 120px（原文+译文），原文子块中心在块内 30px 处：
        // 原文中心口径下原文中心恰落锚点，整块中心在锚点下方 30px
        val anchor = 948f
        val followTop = 700f
        val centerInBlock = lyricCenterInBlockPx(
            basis = LyricAnchorBasis.ORIGINAL_CENTER,
            blockHeightPx = 120f,
            originalCenterPx = 30f,
        )
        assertEquals(30f, centerInBlock, 0.001f)
        val offset = lyricAnchorOffsetPx(anchor, followTop, centerInBlock)
        assertTrue(abs(followTop + offset + centerInBlock - anchor) <= 0.5f)
        assertTrue(abs(followTop + offset + 60f - anchor - 30f) <= 0.5f)
        // 偏移 rint 整像素，文字不发虚
        assertEquals(offset, kotlin.math.floor(offset), 0.001f)
    }

    @Test
    fun anchorOffset_blockCenterBasisAndUnreportedFallback() {
        // 整块中心选项：无视原文子块位置，块中心落锚点（旧行为保留可选）
        assertEquals(
            60f,
            lyricCenterInBlockPx(LyricAnchorBasis.BLOCK_CENTER, 120f, 30f),
            0.001f,
        )
        // 原文中心未上报（未入窗/原词关）：回退整块中心，不猜不跳
        assertEquals(
            60f,
            lyricCenterInBlockPx(LyricAnchorBasis.ORIGINAL_CENTER, 120f, null),
            0.001f,
        )
        val offset = lyricAnchorOffsetPx(948f, 700f, 60f)
        assertTrue(abs(700f + offset + 60f - 948f) <= 0.5f)
    }

    @Test
    fun lineTopsAndRipple_unchangedSemantics() {
        val tops = lyricLineTopsPx(listOf(72f, 72f, 120f, 72f), 18f)
        assertEquals(listOf(0f, 90f, 180f, 318f), tops.toList())
        assertEquals(0, lyricLineTopsPx(emptyList(), 18f).size)
        assertEquals(0L, lyricRippleDelayMs(0, 50, enabled = true))
        assertEquals(150L, lyricRippleDelayMs(-3, 50, enabled = true))
        assertEquals(250L, lyricRippleDelayMs(99, 50, enabled = true))
        assertEquals(0L, lyricRippleDelayMs(3, 50, enabled = false))
    }
}

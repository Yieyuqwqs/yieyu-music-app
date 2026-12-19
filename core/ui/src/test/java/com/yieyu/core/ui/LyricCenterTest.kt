package com.yieyu.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 歌词锚点定位纯数学（坤音每行 Animatable 法）：tops 累加、偏移 = 锚点 - 当前行中心、
 * ripple 延迟封顶。 */
class LyricCenterTest {

    @Test
    fun lineTops_accumulateHeightsAndSpacing() {
        val tops = lyricLineTopsPx(listOf(72f, 72f, 120f, 72f), 18f)
        assertEquals(listOf(0f, 90f, 180f, 318f), tops.toList())
        assertEquals(0, lyricLineTopsPx(emptyList(), 18f).size)
    }

    @Test
    fun anchorOffset_activeCenterLandsOnAnchor() {
        val heights = listOf(72f, 72f, 120f, 72f)
        val tops = lyricLineTopsPx(heights, 18f)
        // 首/中/末行都构造上落锚点（整像素误差 ≤0.5），不靠内边距
        heights.indices.forEach { index ->
            val offset = lyricAnchorOffsetPx(948f, tops[index], heights[index])
            val center = tops[index] + offset + heights[index] / 2f
            assertTrue(
                "第 $index 行中心 $center 应在锚点 948",
                kotlin.math.abs(center - 948f) <= 0.5f,
            )
        }
        // rint 整像素：偏移本身是整数值，文字不发虚
        val offset = lyricAnchorOffsetPx(948.4f, tops[2], heights[2])
        assertEquals(offset, kotlin.math.floor(offset), 0.001f)
    }

    @Test
    fun rippleDelay_growsWithDistanceAndCaps() {
        assertEquals(0L, lyricRippleDelayMs(0, 50, enabled = true))
        assertEquals(150L, lyricRippleDelayMs(3, 50, enabled = true))
        assertEquals(150L, lyricRippleDelayMs(-3, 50, enabled = true))
        assertEquals(250L, lyricRippleDelayMs(99, 50, enabled = true))
        assertEquals(0L, lyricRippleDelayMs(3, 50, enabled = false))
    }

    @Test
    fun rippleGate_deadlineSurvivesEffectRestarts() {
        val gate = LyricRippleGate()
        // 距离 3 行 × 50ms：30/80ms 处 effect 重启只剩剩余延迟
        assertEquals(150L, gate.remainingMs(10, 150L, nowMs = 1_000L))
        assertEquals(120L, gate.remainingMs(10, 150L, nowMs = 1_030L))
        assertEquals(70L, gate.remainingMs(10, 150L, nowMs = 1_080L))
        assertEquals(0L, gate.remainingMs(10, 150L, nowMs = 1_150L))
    }

    @Test
    fun rippleGate_staggerOffZeroesAndNextLineRearms() {
        val gate = LyricRippleGate()
        assertEquals(150L, gate.remainingMs(11, 150L, nowMs = 2_000L))
        // 交错开关关掉：延迟清零立刻出发
        assertEquals(0L, gate.remainingMs(11, 0L, nowMs = 2_040L))
        assertEquals(100L, gate.remainingMs(12, 100L, nowMs = 3_000L))
        gate.reset(12)
        assertEquals(0L, gate.remainingMs(12, 100L, nowMs = 3_010L))
    }

    @Test
    fun rippleGate_animationDeadlineSurvivesJitterRestarts() {
        val gate = LyricRippleGate()
        // 延迟 150 + 时长 600：deadline 钉在出发后 750ms
        assertEquals(150L, gate.remainingMs(20, 150L, 1_000L, durationMs = 600L))
        assertEquals(600L, gate.animationRemainingMs(1_150L, fallbackMs = 600L))
        // 行高回填在 400ms 处重启 effect：只剩 350ms，不重跑整段 600
        assertEquals(0L, gate.remainingMs(20, 150L, 1_400L, durationMs = 600L))
        assertEquals(350L, gate.animationRemainingMs(1_400L, fallbackMs = 600L))
        // deadline 过了回退完整时长（下一行由 follow 变化重新钉）
        assertEquals(600L, gate.animationRemainingMs(1_800L, fallbackMs = 600L))
    }
}

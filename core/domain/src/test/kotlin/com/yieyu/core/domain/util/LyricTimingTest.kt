package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricTimingTest {

    @Test
    fun wordEnd_prefersDurationThenNextStartThenFallback() {
        assertEquals(1_500L, LyricTiming.wordEndMs(1_000L, 500L, 2_000L))
        assertEquals(2_000L, LyricTiming.wordEndMs(1_000L, 0L, 2_000L))
        assertEquals(1_600L, LyricTiming.wordEndMs(1_000L, 0L, null))
        // 下一字时间不合法（<= 开始）时也不能让结束 <= 开始
        assertEquals(1_600L, LyricTiming.wordEndMs(1_000L, 0L, 900L))
    }

    @Test
    fun wordProgress_clamps() {
        assertEquals(0f, LyricTiming.wordProgress(500L, 1_000L, 2_000L))
        assertEquals(0.5f, LyricTiming.wordProgress(1_500L, 1_000L, 2_000L))
        assertEquals(1f, LyricTiming.wordProgress(2_500L, 1_000L, 2_000L))
    }

    @Test
    fun charProgress_isContinuousAcrossCharacters() {
        // 4 个字唱到一半：第 0、1 字全亮，第 2 字刚开始，第 3 字未亮
        assertEquals(1f, LyricTiming.charProgress(0.5f, 0, 4))
        assertEquals(1f, LyricTiming.charProgress(0.5f, 1, 4))
        assertEquals(0f, LyricTiming.charProgress(0.5f, 2, 4))
        // 唱到 62.5%：第 2 字亮一半——平滑插值，不是跳变
        assertEquals(0.5f, LyricTiming.charProgress(0.625f, 2, 4))
        assertEquals(0f, LyricTiming.charProgress(0.625f, 3, 4))
    }

    @Test
    fun depthBlur_currentLineClearAndSaturatesWithDistance() {
        // 当前行清晰，邻行轻糊，越远越糊但封顶在最大半径
        assertEquals(0f, LyricTiming.depthBlurRadiusDp(0, 12f, 0.45f))
        assertEquals(0f, LyricTiming.depthBlurRadiusDp(-1, 12f, 0.45f))
        val d1 = LyricTiming.depthBlurRadiusDp(1, 12f, 0.45f)
        val d2 = LyricTiming.depthBlurRadiusDp(2, 12f, 0.45f)
        val d5 = LyricTiming.depthBlurRadiusDp(5, 12f, 0.45f)
        val d20 = LyricTiming.depthBlurRadiusDp(20, 12f, 0.45f)
        assertEquals(5.4f, d1, 0.01f)
        assertTrue(d1 < d2 && d2 < d5 && d5 <= d20)
        assertTrue(d20 <= 12f)
        // 衰减强度越大，邻行糊得越快
        assertTrue(
            LyricTiming.depthBlurRadiusDp(1, 12f, 0.9f) >
                LyricTiming.depthBlurRadiusDp(1, 12f, 0.2f),
        )
    }

    @Test
    fun depthBlur_clampsBadInputs() {
        assertEquals(0f, LyricTiming.depthBlurRadiusDp(3, 0f, 0.45f))
        assertEquals(0f, LyricTiming.depthBlurRadiusDp(3, -5f, 0.45f))
        assertEquals(0f, LyricTiming.depthBlurRadiusDp(3, Float.NaN, 0.45f))
        // falloff 超界/NaN 不炸：钳到 [0.1, 1] 或回退默认
        assertTrue(LyricTiming.depthBlurRadiusDp(1, 12f, 5f) <= 12f)
        assertTrue(LyricTiming.depthBlurRadiusDp(1, 12f, Float.NaN) > 0f)
    }

    @Test
    fun interlude_onlyDuringLongGaps() {
        // 当前行 10s 唱完，下一行 20s：12s 时是间奏，17s 时快到了不是
        assertTrue(LyricTiming.isInterlude(12_000L, 10_000L, 20_000L))
        assertFalse(LyricTiming.isInterlude(17_000L, 10_000L, 20_000L))
        // 还在唱当前行
        assertFalse(LyricTiming.isInterlude(9_000L, 10_000L, 20_000L))
        // 最后一行之后没有间奏点
        assertFalse(LyricTiming.isInterlude(30_000L, 10_000L, null))
        // 前奏：第一行还远
        assertTrue(LyricTiming.isInterlude(0L, null, 12_000L))
        assertFalse(LyricTiming.isInterlude(0L, null, 3_000L))
    }
}

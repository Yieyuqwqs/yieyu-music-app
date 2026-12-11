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
    fun depthBlur_appleMusicGradient() {
        // 当前行绝对清晰；默认 max=10/falloff=0.45：邻行 2.8、d2=5.5、d3=8、d>=4 封顶
        assertEquals(0f, LyricTiming.depthBlurRadiusDp(0, 10f, 0.45f))
        assertEquals(0f, LyricTiming.depthBlurRadiusDp(-1, 10f, 0.45f))
        assertEquals(2.8f, LyricTiming.depthBlurRadiusDp(1, 10f, 0.45f), 0.01f)
        assertEquals(5.5f, LyricTiming.depthBlurRadiusDp(2, 10f, 0.45f), 0.01f)
        assertEquals(8f, LyricTiming.depthBlurRadiusDp(3, 10f, 0.45f), 0.01f)
        assertEquals(10f, LyricTiming.depthBlurRadiusDp(4, 10f, 0.45f), 0.01f)
        assertEquals(10f, LyricTiming.depthBlurRadiusDp(20, 10f, 0.45f), 0.01f)
        // 旧存档 max=12：邻行 3.36 仍在 2~4dp 目标区，不整片重糊
        assertEquals(3.36f, LyricTiming.depthBlurRadiusDp(1, 12f, 0.45f), 0.01f)
        // 衰减强度越大，邻行糊得越快；封顶不受影响
        assertTrue(
            LyricTiming.depthBlurRadiusDp(1, 10f, 0.9f) >
                LyricTiming.depthBlurRadiusDp(1, 10f, 0.2f),
        )
        assertEquals(10f, LyricTiming.depthBlurRadiusDp(9, 10f, 0.2f), 0.01f)
    }

    @Test
    fun depthAlpha_gradient() {
        assertEquals(1f, LyricTiming.depthAlpha(0))
        assertEquals(0.5f, LyricTiming.depthAlpha(1))
        assertEquals(0.35f, LyricTiming.depthAlpha(2))
        assertEquals(0.25f, LyricTiming.depthAlpha(3))
        assertEquals(0.25f, LyricTiming.depthAlpha(30))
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

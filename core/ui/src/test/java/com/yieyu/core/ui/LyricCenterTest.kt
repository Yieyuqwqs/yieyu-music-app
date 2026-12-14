package com.yieyu.core.ui

import com.yieyu.core.domain.lyric.lyricAnchorOffsetPx
import com.yieyu.core.domain.lyric.lyricLineTopsPx
import com.yieyu.core.domain.lyric.lyricRippleDelayMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 歌词锚点定位纯数学（坤音每行 Animatable 法）：
 * tops 累加、偏移 = 锚点 - (行顶 + 对齐点块内偏移)、ripple 延迟封顶
 * （纯数学已下沉 domain LyricAnchorMath，三不变量单测在 domain）。
 * 锚点位置本身（屏幕正中心换算）在 C++ lyric_center.h，
 * 由 core/native/src/test/host/lyric_center_host_test.cpp 钉住。
 */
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
            val offset = lyricAnchorOffsetPx(948f, tops[index], heights[index] / 2f)
            val center = tops[index] + offset + heights[index] / 2f
            assertTrue(
                "第 $index 行中心 $center 应在锚点 948",
                kotlin.math.abs(center - 948f) <= 0.5f,
            )
        }
        // rint 整像素：偏移本身是整数值，文字不发虚
        val offset = lyricAnchorOffsetPx(948.4f, tops[2], heights[2] / 2f)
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
}

package com.yieyu.feature.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerPagerLogicTest {

    private val width = 1000f
    private val fling = 700f
    private val minFlingOffset = 24f

    private fun flip(offset: Float, velocityX: Float, showLyrics: Boolean) =
        pagerShouldFlip(offset, velocityX, width, showLyrics, fling, minFlingOffset)

    @Test
    fun rubberOffset_insideRangeIsOneToOne() {
        assertEquals(-400f, pagerRubberOffset(-400f, -width, 0f), 0.001f)
        assertEquals(0f, pagerRubberOffset(0f, -width, 0f), 0.001f)
        assertEquals(400f, pagerRubberOffset(400f, 0f, width), 0.001f)
    }

    @Test
    fun rubberOffset_beyondEdgeDamped() {
        // 封面页右滑（无上一页）：只跟 0.35 手
        assertEquals(70f, pagerRubberOffset(200f, -width, 0f), 0.001f)
        // 歌词页左滑（无下一页）：同理
        assertEquals(-70f, pagerRubberOffset(-200f, 0f, width), 0.001f)
        // 拖过整页宽也只多跟阻尼部分
        assertEquals(-1070f, pagerRubberOffset(-1200f, -width, 0f), 0.001f)
    }

    @Test
    fun coverPage_leftDragPastThresholdFlipsToLyrics() {
        assertTrue(flip(-281f, 0f, showLyrics = false))
        assertFalse(flip(-279f, 0f, showLyrics = false))
        // 右滑永远不翻页（不切歌、不循环）
        assertFalse(flip(500f, 2000f, showLyrics = false))
    }

    @Test
    fun lyricsPage_rightDragPastThresholdFlipsToCover() {
        assertTrue(flip(281f, 0f, showLyrics = true))
        assertFalse(flip(279f, 0f, showLyrics = true))
        assertFalse(flip(-500f, -2000f, showLyrics = true))
    }

    @Test
    fun fling_flipsEarlyButNeedsMinimumOffset() {
        assertTrue(flip(-40f, -900f, showLyrics = false))
        assertTrue(flip(40f, 900f, showLyrics = true))
        // 原地抖动：速度够但位移太小不误翻
        assertFalse(flip(-10f, -900f, showLyrics = false))
        // 慢拖未过阈值回位
        assertFalse(flip(-100f, -100f, showLyrics = false))
    }

    @Test
    fun zeroWidth_neverFlips() {
        assertFalse(pagerShouldFlip(-500f, -2000f, 0f, false, fling, minFlingOffset))
    }
}

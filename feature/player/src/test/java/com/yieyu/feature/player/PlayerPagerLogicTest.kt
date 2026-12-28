package com.yieyu.feature.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.yieyu.feature.player.sections.PagerDirection
import com.yieyu.feature.player.sections.pagerDirectionLock
import com.yieyu.feature.player.sections.pagerFlipTargetOffset
import com.yieyu.feature.player.sections.pagerLayerTranslationX
import com.yieyu.feature.player.sections.pagerRubberOffset
import com.yieyu.feature.player.sections.pagerShouldFlip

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

    // 缩放后封面右边缘 / 歌词左边缘（绕中心缩放，边缘内缩一半）
    private fun coverRightEdge(offset: Float, currentIndex: Int, scale: Float) =
        pagerLayerTranslationX(0, currentIndex, offset, width, scale) +
            width - (1f - scale) * width / 2f

    private fun lyricsLeftEdge(offset: Float, currentIndex: Int, scale: Float) =
        pagerLayerTranslationX(1, currentIndex, offset, width, scale) +
            (1f - scale) * width / 2f

    @Test
    fun layerTranslation_seamEdgesCoincideAtEveryProgress() {
        // 封面→歌词：出层 scale 1→0.97、入层 0.97→1，接缝恒重合
        for (p in listOf(0f, 0.28f, 0.5f, 0.9f, 0.99f, 1f)) {
            assertEquals(
                coverRightEdge(-p * width, 0, 1f - 0.03f * p),
                lyricsLeftEdge(-p * width, 0, 0.97f + 0.03f * p),
                0.001f,
            )
            // 歌词→封面同理
            assertEquals(
                coverRightEdge(p * width, 1, 0.97f + 0.03f * p),
                lyricsLeftEdge(p * width, 1, 1f - 0.03f * p),
                0.001f,
            )
        }
    }

    @Test
    fun layerTranslation_landsExactlyAtZeroNoPeek() {
        // 翻页落位：入层横移恰为 0（完全落位），出层恰滑出视口
        assertEquals(0f, pagerLayerTranslationX(1, 0, -width, width, 1f), 0.001f)
        assertEquals(0f, coverRightEdge(-width, 0, 0.97f), 0.001f)
        assertEquals(0f, pagerLayerTranslationX(0, 1, width, width, 1f), 0.001f)
        assertEquals(width, lyricsLeftEdge(width, 1, 0.97f), 0.001f)
        // settled 当前页零位移；越界橡皮筋时邻页不探进视口
        assertEquals(0f, pagerLayerTranslationX(0, 0, 0f, width, 1f), 0.001f)
        assertTrue(lyricsLeftEdge(70f, 0, 0.97f) >= width)
        assertTrue(coverRightEdge(-70f, 1, 0.97f) <= 0f)
    }

    @Test
    fun flipTargetOffset_requestingCurrentPageAnimatesBackToZero() {
        // 翻页动画进行中按返回：settled 面仍是封面、请求封面，
        // 目标位移 0 动画回位（旧实现同页早退，动画仍翻过去）
        assertEquals(0f, pagerFlipTargetOffset(false, showLyrics = false, width), 0.001f)
        assertEquals(0f, pagerFlipTargetOffset(true, showLyrics = true, width), 0.001f)
        // 正常点按翻页：目标为整页宽、方向与横滑一致
        assertEquals(-width, pagerFlipTargetOffset(true, showLyrics = false, width), 0.001f)
        assertEquals(width, pagerFlipTargetOffset(false, showLyrics = true, width), 0.001f)
    }

    @Test
    fun directionLock_symmetricDistanceForVerticalYield() {
        val lock = 11f
        // 斜向滚歌词：纵向分量先占优即让路，不等 touchSlop
        // （旧实现 dy=12 时纵向未让路、dx 继续增长先锁横向抢手势）
        assertEquals(PagerDirection.VERTICAL, pagerDirectionLock(10f, 12f, lock))
        assertEquals(PagerDirection.VERTICAL, pagerDirectionLock(-12f, 12f, lock))
        // 横向占优 1.15 倍才锁分页；接近对角未占优时不定
        assertEquals(PagerDirection.HORIZONTAL, pagerDirectionLock(-14f, 10f, lock))
        assertEquals(PagerDirection.UNDECIDED, pagerDirectionLock(12f, 11f, lock))
        assertEquals(PagerDirection.UNDECIDED, pagerDirectionLock(5f, 5f, lock))
    }

    @Test
    fun zeroWidth_neverFlips() {
        assertFalse(pagerShouldFlip(-500f, -2000f, 0f, false, fling, minFlingOffset))
    }
}

package com.yieyu.core.domain

import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.util.LyricWallpaperPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricWallpaperPlanTest {

    private fun lines(vararg texts: String): List<LyricLine> =
        texts.mapIndexed { index, text -> LyricLine(timeMs = index * 1000L, text = text) }

    @Test
    fun selectLines_skipsBlanksAndClampsCount() {
        val lyric = lines("第一行", "", "  ", "第二行", "第三行", "第四行")
        assertEquals(
            listOf("第二行", "第三行"),
            LyricWallpaperPlan.selectLines(lyric, startIndex = 3, count = 2),
        )
        val all = LyricWallpaperPlan.selectLines(
            lyric, startIndex = 0, count = LyricWallpaperPlan.MAX_LINES + 10,
        )
        assertEquals(listOf("第一行", "第二行", "第三行", "第四行"), all)
    }

    @Test
    fun selectLines_startBeyondEnd_takesLastLine() {
        val lyric = lines("甲", "乙")
        assertEquals(
            listOf("乙"),
            LyricWallpaperPlan.selectLines(lyric, startIndex = 999, count = 4),
        )
    }

    @Test
    fun selectLines_emptyLyric_isEmpty() {
        assertTrue(LyricWallpaperPlan.selectLines(emptyList(), 0, 4).isEmpty())
        assertTrue(
            LyricWallpaperPlan.selectLines(lines("", "  "), 0, 4).isEmpty(),
        )
    }

    @Test
    fun cleanLine_collapsesWhitespace() {
        assertEquals("你 好 世界", LyricWallpaperPlan.cleanLine("  你　好   世界 "))
    }

    @Test
    fun canvasSize_defaultsAndClamps() {
        val default = LyricWallpaperPlan.canvasSize(0, 0)
        assertEquals(LyricWallpaperPlan.DEFAULT_WIDTH_PX, default.widthPx)
        assertEquals(LyricWallpaperPlan.DEFAULT_HEIGHT_PX, default.heightPx)

        val huge = LyricWallpaperPlan.canvasSize(10_000, 10_000)
        assertTrue(huge.widthPx <= LyricWallpaperPlan.MAX_WIDTH_PX)
        assertTrue(huge.heightPx <= LyricWallpaperPlan.MAX_HEIGHT_PX)
        // 宽高比保持（正方形输入钳制后仍近似正方形，允许取整误差）
        assertTrue(kotlin.math.abs(huge.widthPx - huge.heightPx) <= 1)

        val tiny = LyricWallpaperPlan.canvasSize(100, 100)
        assertTrue(tiny.widthPx >= 720)
        assertTrue(tiny.heightPx >= 1280)
    }

    @Test
    fun fontSizeRatio_moreLinesSmallerFont() {
        val ratios = (1..LyricWallpaperPlan.MAX_LINES).map {
            LyricWallpaperPlan.fontSizeRatio(it)
        }
        assertEquals(ratios.sortedDescending(), ratios)
        assertTrue(ratios.all { it > 0f })
    }
}

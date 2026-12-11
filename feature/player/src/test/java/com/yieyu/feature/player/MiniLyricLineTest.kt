package com.yieyu.feature.player

import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.LyricWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MiniLyricLineTest {

    private val worded = listOf(
        LyricLine(
            timeMs = 10_000L,
            text = "第一行",
            words = listOf(
                LyricWord("第一", 10_000L, 1_000L),
                LyricWord("行", 11_000L, 1_000L),
            ),
        ),
        LyricLine(timeMs = 30_000L, text = "第二行"),
        LyricLine(
            timeMs = 40_000L,
            text = "最后一行",
            words = listOf(LyricWord("最后一行", 40_000L, 2_000L)),
        ),
    )

    @Test
    fun preludeAndEmpty_fallBackToArtist() {
        assertNull(selectMiniLyricLine(worded, 0L))
        assertNull(selectMiniLyricLine(worded, 9_999L))
        assertNull(selectMiniLyricLine(emptyList(), 10_000L))
    }

    @Test
    fun currentLine_followsPosition() {
        assertEquals("第一行", selectMiniLyricLine(worded, 10_000L)?.text)
        assertEquals("第二行", selectMiniLyricLine(worded, 30_500L)?.text)
    }

    @Test
    fun interludeAfterWordedLine_fallsBackToArtist() {
        // 第一行 12s 唱完，下一行 30s：间奏中回退歌手名，不挂着旧行
        assertNull(selectMiniLyricLine(worded, 20_000L))
        // 距下一行不足间奏阈值时恢复显示当前行语义（仍是第一行直到第二行到点）
        assertEquals("第一行", selectMiniLyricLine(worded, 26_000L)?.text)
    }

    @Test
    fun lineOnlyLongGap_keepsCurrentLineLikePlayer() {
        // 只有行级时间不猜唱完时刻：与沉浸歌词/车载同一口径
        val lines = listOf(
            LyricLine(timeMs = 0L, text = "甲"),
            LyricLine(timeMs = 60_000L, text = "乙"),
        )
        assertEquals("甲", selectMiniLyricLine(lines, 45_000L)?.text)
    }

    @Test
    fun blankLineAndOutro_fallBackToArtist() {
        val lines = listOf(
            LyricLine(timeMs = 0L, text = "甲"),
            LyricLine(timeMs = 5_000L, text = ""),
            LyricLine(timeMs = 20_000L, text = "乙"),
        )
        assertNull(selectMiniLyricLine(lines, 6_000L))
        // 尾奏：末行唱完超过间奏阈值回退；刚唱完不久仍显示末行
        assertEquals("最后一行", selectMiniLyricLine(worded, 44_000L)?.text)
        assertNull(selectMiniLyricLine(worded, 50_000L))
    }
}

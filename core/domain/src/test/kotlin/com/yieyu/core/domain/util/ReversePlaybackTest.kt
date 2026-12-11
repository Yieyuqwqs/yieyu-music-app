package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReversePlaybackTest {

    @Test
    fun mapping_isInvolution() {
        val duration = 240_000L
        for (position in listOf(0L, 1L, 60_000L, 239_999L, 240_000L)) {
            val reversed = ReversePlaybackLogic.toReversedPositionMs(position, duration)
            assertEquals(
                position,
                ReversePlaybackLogic.toOriginalPositionMs(reversed, duration),
            )
        }
        // 原曲开头 = 反转文件结尾；原曲 1 分钟处 = 反转文件倒数 1 分钟
        assertEquals(240_000L, ReversePlaybackLogic.toReversedPositionMs(0L, duration))
        assertEquals(180_000L, ReversePlaybackLogic.toReversedPositionMs(60_000L, duration))
    }

    @Test
    fun mapping_clampsOutOfRange() {
        assertEquals(0L, ReversePlaybackLogic.toReversedPositionMs(999_999L, 240_000L))
        assertEquals(240_000L, ReversePlaybackLogic.toReversedPositionMs(-5L, 240_000L))
        assertEquals(0L, ReversePlaybackLogic.toReversedPositionMs(100L, 0L))
    }

    @Test
    fun cacheKey_stableAndDistinct() {
        val a = ReversePlaybackLogic.cacheKey("content://x/1", 1000L, 2000L)
        val b = ReversePlaybackLogic.cacheKey("content://x/1", 1000L, 2000L)
        val c = ReversePlaybackLogic.cacheKey("content://x/2", 1000L, 2000L)
        val d = ReversePlaybackLogic.cacheKey("content://x/1", 1001L, 2000L)
        assertEquals(a, b)
        assertNotEquals(a, c)
        assertNotEquals(a, d)
        assertTrue(a.startsWith("rev_"))
    }

    @Test
    fun title_suffix() {
        assertEquals("歌名（倒放）", ReversePlaybackLogic.reversedTitle("歌名"))
        assertTrue(ReversePlaybackLogic.isReversedTitle("歌名（倒放）"))
        assertFalse(ReversePlaybackLogic.isReversedTitle("歌名"))
    }
}

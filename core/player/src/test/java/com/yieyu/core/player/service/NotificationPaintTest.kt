package com.yieyu.core.player.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 通知文案与进度的边界测试。
 *
 * 这些值错了不会崩，只会让人看到"空标题/负进度/100% 卡住"——
 * 而这种界面问题排查成本极高（要在真机上看通知），所以在这里一次钉死。
 */
class NotificationPaintTest {

    @Test
    fun subtitle_joinsArtistAndAlbum() {
        assertEquals("周杰伦 · 叶惠美", NotificationPaint.subtitle("周杰伦", "叶惠美"))
    }

    @Test
    fun subtitle_skipsMissingParts() {
        assertEquals("周杰伦", NotificationPaint.subtitle("周杰伦", null))
        assertEquals("叶惠美", NotificationPaint.subtitle(null, "叶惠美"))
        assertEquals("", NotificationPaint.subtitle(null, null))
        assertEquals("", NotificationPaint.subtitle("  ", ""))
    }

    @Test
    fun progress_handlesUnsetDuration() {
        // media3 的 C.TIME_UNSET 就是 Long.MIN_VALUE：直接相除会溢出成天文数字
        assertEquals(0, NotificationPaint.progressPercent(30_000L, Long.MIN_VALUE))
        assertEquals(0, NotificationPaint.progressPercent(30_000L, 0L))
    }

    @Test
    fun progress_clampsBothEnds() {
        assertEquals(0, NotificationPaint.progressPercent(-5_000L, 100_000L))
        assertEquals(50, NotificationPaint.progressPercent(50_000L, 100_000L))
        assertEquals(100, NotificationPaint.progressPercent(200_000L, 100_000L))
    }

    @Test
    fun content_fallsBackToUnknownTitle() {
        val empty = NotificationPaint.content("   ", "歌手", "专辑", isPlaying = false, 0L, 0L)
        assertEquals(NotificationPaint.UNKNOWN_TITLE, empty.title)
        assertFalse("时长未知时不该画进度", empty.hasProgress)
    }

    @Test
    fun content_keepsRealValues() {
        val full = NotificationPaint.content("降温", "Zzh", "降温", isPlaying = true, 60_000L, 240_000L)
        assertEquals("降温", full.title)
        assertEquals("Zzh · 降温", full.subtitle)
        assertTrue(full.hasProgress)
        assertEquals(25, full.progress)
        assertTrue(full.isPlaying)
    }
}

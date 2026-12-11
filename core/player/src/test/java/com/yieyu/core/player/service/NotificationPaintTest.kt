package com.yieyu.core.player.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 媒体通知文案层级与封面取色的边界测试。
 *
 * 这些值错了不会崩，只会让人看到"标题副标题颠倒/空副标题/白底封面配白字"，
 * 而排查要上真机看通知栏，所以在这里一次钉死。
 */
class NotificationPaintTest {

    @Test
    fun content_titleArtistAlbumHierarchy() {
        val content = NotificationPaint.content("晴天", "周杰伦", "叶惠美")
        assertEquals("晴天", content.title)
        assertEquals("周杰伦", content.text)
        assertEquals("叶惠美", content.subText)
    }

    @Test
    fun content_missingArtist_albumMovesUpWithoutDuplication() {
        val content = NotificationPaint.content("晴天", "  ", "叶惠美")
        assertEquals("叶惠美", content.text)
        assertNull("专辑已顶到正文，副行不能再重复一遍", content.subText)
    }

    @Test
    fun content_albumSameAsArtist_noSubText() {
        val content = NotificationPaint.content("降温", "Zzh", "Zzh")
        assertEquals("Zzh", content.text)
        assertNull(content.subText)
    }

    @Test
    fun content_blankTitle_fallsBack() {
        val content = NotificationPaint.content("   ", "歌手", null)
        assertEquals(NotificationPaint.UNKNOWN_TITLE, content.title)
        assertEquals("歌手", content.text)
        assertNull(content.subText)
    }

    @Test
    fun content_allMissing_emptyTextNoSubText() {
        val content = NotificationPaint.content(null, null, null)
        assertEquals(NotificationPaint.UNKNOWN_TITLE, content.title)
        assertEquals("", content.text)
        assertNull(content.subText)
    }

    @Test
    fun accent_transparentPixels_returnsNull() {
        assertNull(NotificationPaint.accentColor(IntArray(16) { 0x00000000 }))
        assertNull(NotificationPaint.accentColor(IntArray(0)))
    }

    @Test
    fun accent_whiteCover_clampedDarkEnoughForLightText() {
        val accent = NotificationPaint.accentColor(IntArray(16) { 0xFFFFFFFF.toInt() })
        assertNotNull(accent)
        val red = (accent!! shr 16) and 0xFF
        assertTrue("白底封面当背景必须压暗，否则浅色文字糊掉，实际 r=$red", red in 100..140)
    }

    @Test
    fun accent_saturatedColorDominatesGray() {
        // 一半纯红一半中灰：按饱和度加权后结果应明显偏红
        val pixels = IntArray(16) { if (it % 2 == 0) 0xFFFF0000.toInt() else 0xFF808080.toInt() }
        val accent = NotificationPaint.accentColor(pixels)!!
        val red = (accent shr 16) and 0xFF
        val green = (accent shr 8) and 0xFF
        assertTrue("强调色应偏红 r=$red g=$green", red > green + 40)
    }

    @Test
    fun accent_nearBlackCover_liftedAbovePureBlack() {
        val accent = NotificationPaint.accentColor(IntArray(16) { 0xFF0A0A12.toInt() })!!
        val blue = accent and 0xFF
        assertTrue("近黑封面要抬一点明度与纯黑通知区分，实际 b=$blue", blue > 0x12)
    }
}

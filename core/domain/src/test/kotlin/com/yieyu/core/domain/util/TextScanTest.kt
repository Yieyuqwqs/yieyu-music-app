package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TextScan 原语口径：字符类与原正则的 ASCII/Unicode 边界逐项钉住。 */
class TextScanTest {

    @Test
    fun collapseSpaces_asciiWhitespaceOnly() {
        assertEquals("a b c", TextScan.collapseSpaces("a \t\n\u000B\u000C\r  b  c"))
        // 不换行空格/全角空格不是 Java 空白，原样保留
        assertEquals("a\u00A0\u00A0b", TextScan.collapseSpaces("a\u00A0\u00A0b"))
        assertEquals("a b", TextScan.collapseSpaces("a\u3000\u3000b") { it == '\u3000' })
        assertEquals("", TextScan.collapseSpaces(""))
    }

    @Test
    fun boundary_cjkAdjacentIsNotBoundary() {
        // Java 词边界认 Unicode 字母：汉字与拉丁相邻无边界，空格/标点才有
        assertFalse(TextScan.isBoundary("卡密Bearer", 2))
        assertTrue(TextScan.isBoundary(" Bearer", 1))
        assertTrue(TextScan.isBoundary("feat. 乙", 4))
        assertFalse(TextScan.isBoundary("feat. 乙", 5))
        assertTrue(TextScan.isBoundary("甲 feat", 2))
    }

    @Test
    fun digitsAfter_triesLaterMarker() {
        assertEquals("123", TextScan.digitsAfter("/playlist/abc/playlist/123", "/playlist/"))
        assertNull(TextScan.digitsAfter("/playlist/abc", "/playlist/"))
        assertEquals("42", TextScan.digitsAfter("/list/ml42x", "/list/ml"))
    }

    @Test
    fun queryParamValue_requiresQuestionOrAmpersand() {
        assertEquals(
            "abc",
            TextScan.queryParamValue("https://x/?code=abc&y=1", "code") { it != '&' },
        )
        assertNull(TextScan.queryParamValue("https://x/code=abc", "code") { it != '&' })
        assertEquals(
            "123",
            TextScan.queryParamValue("https://x/?deadline=123x", "deadline", TextScan::isDigit),
        )
    }

    @Test
    fun firstHttpUrl_stopsAtSharePunctuation() {
        assertEquals(
            "https://music.163.com/playlist?id=1",
            TextScan.firstHttpUrl("分享 https://music.163.com/playlist?id=1，好听"),
        )
        assertEquals(
            "http://a.b/c",
            TextScan.firstHttpUrl("（http://a.b/c）"),
        )
        assertNull(TextScan.firstHttpUrl("HTTPS://a.b/c"))
        assertNull(TextScan.firstHttpUrl("https://"))
    }

    @Test
    fun standalone404_andErrorPlaceholder() {
        assertTrue(TextScan.containsStandalone404("HTTP 404 not found"))
        assertFalse(TextScan.containsStandalone404("id=14045"))
        assertFalse(TextScan.containsStandalone404("4040"))
        assertTrue(TextScan.containsErrorPlaceholderMp3("https://x/er/error.mp3"))
        assertTrue(TextScan.containsErrorPlaceholderMp3("https://x/EROR.MP3"))
        assertTrue(TextScan.containsErrorPlaceholderMp3("https://x/error.mp3?sign=1"))
        assertFalse(TextScan.containsErrorPlaceholderMp3("https://x/errors.mp3"))
    }

    @Test
    fun allMatch_shapeBounds() {
        assertTrue(TextScan.allMatch("abc-1_2", 1, 32) {
            it in 'a'..'z' || TextScan.isDigit(it) || it == '_' || it == '-'
        })
        assertFalse(TextScan.allMatch("", 1, 32) { true })
        assertFalse(TextScan.allMatch("Abc", 1, 32) { it in 'a'..'z' })
    }

    @Test
    fun indexOfIgnoreCase_asciiOnly() {
        assertEquals(2, TextScan.indexOfIgnoreCase("xxBeArEr", "bearer"))
        assertEquals(-1, TextScan.indexOfIgnoreCase("\u212Aey", "key"))
    }
}

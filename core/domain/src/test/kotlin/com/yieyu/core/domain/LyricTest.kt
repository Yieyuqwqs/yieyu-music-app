package com.yieyu.core.domain

import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.util.safeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricTest {

    private val lyric = Lyric(
        listOf(
            LyricLine(1_000L, "第一句"),
            LyricLine(5_000L, "第二句"),
            LyricLine(9_000L, "第三句"),
        ),
    )

    @Test
    fun lineAt_returnsActiveLine() {
        assertEquals("第二句", lyric.lineAt(6_000L)?.text)
    }

    @Test
    fun lineAt_exactlyOnTimestamp_returnsThatLine() {
        assertEquals("第二句", lyric.lineAt(5_000L)?.text)
    }

    @Test
    fun lineAt_beforeFirstLine_returnsNull() {
        assertNull(lyric.lineAt(500L))
    }

    @Test
    fun lineAt_afterLastLine_returnsLast() {
        assertEquals("第三句", lyric.lineAt(60_000L)?.text)
    }

    @Test
    fun empty_hasNoLines() {
        assertTrue(Lyric.EMPTY.lines.isEmpty())
        assertNull(Lyric.EMPTY.lineAt(0L))
    }

    @Test
    fun safeResult_wrapsFailure() {
        val result = safeResult<Int> { throw IllegalStateException("boom") }
        assertTrue(result.isFailure)
        assertEquals("boom", result.exceptionOrNull()?.message)
    }

    @Test
    fun safeResult_keepsSuccess() {
        assertEquals(7, safeResult { 7 }.getOrNull() ?: 0)
    }
}

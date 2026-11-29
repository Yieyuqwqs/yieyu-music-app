package com.yieyu.core.domain

import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 译文合并（C 解析器分别解析正文/译文，这里是纯领域的对齐逻辑） */
class LyricTranslationTest {

    private fun lyric(vararg pairs: Pair<Long, String>) =
        Lyric(pairs.map { LyricLine(it.first, it.second) })

    @Test
    fun mergesTranslationByTime() {
        val main = lyric(1_000L to "夜航星", 3_000L to "向北航行")
        val translation = lyric(1_000L to "Night Voyager", 3_000L to "Sail north")

        val merged = main.withTranslation(translation)

        assertEquals("Night Voyager", merged.lines[0].translation)
        assertEquals("Sail north", merged.lines[1].translation)
        assertEquals("夜航星", merged.lines[0].text)
    }

    @Test
    fun toleratesTimestampJitter() {
        val main = lyric(10_000L to "原文")
        val translation = lyric(10_040L to "译文")   // 差 40ms

        assertEquals("译文", main.withTranslation(translation).lines[0].translation)
    }

    @Test
    fun ignoresLinesTooFarAway() {
        val main = lyric(10_000L to "原文")
        val translation = lyric(10_500L to "不匹配的译文")

        assertNull(main.withTranslation(translation).lines[0].translation)
    }

    @Test
    fun keepsOriginalWhenTranslationIsEmpty() {
        val main = lyric(1_000L to "原文")

        // 没有译文 → 原样返回
        assertEquals(main, main.withTranslation(Lyric.EMPTY))
        // 反过来：正文为空时，给再多译文也还是空的（不该凭空造行）
        assertEquals(Lyric.EMPTY, Lyric.EMPTY.withTranslation(lyric(1_000L to "x")))
    }

    @Test
    fun skipsIdenticalText() {
        // 有些歌「译文」和原文一模一样（纯音乐/同语言），不该重复显示两行
        val main = lyric(1_000L to "Instrumental")

        assertNull(main.withTranslation(lyric(1_000L to "Instrumental")).lines[0].translation)
    }
}

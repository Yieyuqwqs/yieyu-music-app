package com.yieyu.core.domain

import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 音译合并（网易云 romalrc）：和译文同一套对齐规则，但**必须独立合并**。
 *
 * 为什么单独测：仓库层原来是"没有译文就直接 return"，加音译时最容易
 * 顺手把音译也一起 return 掉——表现为"日韩曲有音译歌词却永远不显示"。
 */
class LyricRomaTest {

    private fun lyric(vararg pairs: Pair<Long, String>) =
        Lyric(pairs.map { LyricLine(it.first, it.second) })

    @Test
    fun mergesRomaByTime() {
        val main = lyric(1_000L to "残酷な天使のテーゼ", 3_000L to "少年よ神話になれ")
        val roma = lyric(1_000L to "Zankoku na tenshi no te-ze", 3_000L to "Shounen yo shinwa ni nare")

        val merged = main.withRoma(roma)

        assertEquals("Zankoku na tenshi no te-ze", merged.lines[0].roma)
        assertEquals("Shounen yo shinwa ni nare", merged.lines[1].roma)
        assertEquals("残酷な天使のテーゼ", merged.lines[0].text)
    }

    @Test
    fun toleratesTimestampJitter() {
        val main = lyric(10_000L to "原文")
        val roma = lyric(10_040L to "genbun")

        assertEquals("genbun", main.withRoma(roma).lines[0].roma)
    }

    @Test
    fun ignoresLinesTooFarAway() {
        val main = lyric(10_000L to "原文")
        val roma = lyric(10_500L to "matigaeru")

        assertNull(main.withRoma(roma).lines[0].roma)
    }

    @Test
    fun sameTextIsNotDuplicated() {
        // 音译和原文完全一样时不要重复显示（中文曲常见：roma 就是原文的拼音版也可能撞行）
        val main = lyric(1_000L to "same")
        val roma = lyric(1_000L to "same")

        assertNull(main.withRoma(roma).lines[0].roma)
    }

    @Test
    fun emptyRomaKeepsOriginal() {
        val main = lyric(1_000L to "原文")

        assertEquals(main, main.withRoma(Lyric.EMPTY))
    }
}

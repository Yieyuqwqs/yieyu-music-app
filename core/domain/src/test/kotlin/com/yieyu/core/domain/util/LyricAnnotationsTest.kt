package com.yieyu.core.domain.util

import com.yieyu.core.domain.util.LyricAnnotations.Segment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricAnnotationsTest {

    @Test
    fun parseFurigana_braceMarkup() {
        val parsed = LyricAnnotations.parseFurigana("{漢字|かんじ}を歌う")
        assertEquals("漢字を歌う", parsed?.mainText)
        assertEquals("かんじ", parsed?.annotation)
        // 多段标记：主词去标记拼接，注音按序拼接
        val multi = LyricAnnotations.parseFurigana("{明日|あした}の{空|そら}")
        assertEquals("明日の空", multi?.mainText)
        assertEquals("あしたそら", multi?.annotation)
    }

    @Test
    fun parseFurigana_parenKana() {
        val half = LyricAnnotations.parseFurigana("漢字(かんじ)")
        assertEquals("漢字", half?.mainText)
        assertEquals("かんじ", half?.annotation)
        val full = LyricAnnotations.parseFurigana("漢字（かんじ）を歌う")
        assertEquals("漢字を歌う", full?.mainText)
        assertEquals("かんじ", full?.annotation)
        // 括号里不是假名（普通备注）不剥、不当注音
        assertNull(LyricAnnotations.parseFurigana("晴天（周杰伦）"))
        assertNull(LyricAnnotations.parseFurigana("Song (Live)"))
    }

    @Test
    fun parseFurigana_romaKanaOnly() {
        // 音译行是假名且原词含汉字：整行作注音
        val parsed = LyricAnnotations.parseFurigana("漢字を歌う", roma = "かんじをうたう")
        assertEquals("漢字を歌う", parsed?.mainText)
        assertEquals("かんじをうたう", parsed?.annotation)
        // 拉丁罗马音不是振假名，不冒充
        assertNull(LyricAnnotations.parseFurigana("漢字を歌う", roma = "kanji wo utau"))
        // 原词无汉字 / 注音与原词相同 / 无来源：不编造
        assertNull(LyricAnnotations.parseFurigana("かなだけ", roma = "かなだけ"))
        assertNull(LyricAnnotations.parseFurigana("普通歌词"))
        assertNull(LyricAnnotations.parseFurigana("普通歌词", roma = null))
        assertNull(LyricAnnotations.parseFurigana("", roma = "かんじ"))
        assertNull(LyricAnnotations.parseFurigana("   "))
        // 内嵌标记优先于 roma 行
        val inlineFirst = LyricAnnotations.parseFurigana(
            "{漢字|かんじ}",
            roma = "べつのよみ",
        )
        assertEquals("かんじ", inlineFirst?.annotation)
    }

    @Test
    fun backingSegments_explicitBrackets() {
        assertEquals(
            listOf(
                Segment("主唱", false),
                Segment("助唱部分", true),
                Segment("继续", false),
            ),
            LyricAnnotations.backingSegments("主唱【助唱部分】继续"),
        )
        assertEquals(
            listOf(Segment("合唱", true), Segment("一起唱", false)),
            LyricAnnotations.backingSegments("[合唱]一起唱"),
        )
        assertEquals(
            listOf(Segment("主唱", false), Segment("啦啦啦", true)),
            LyricAnnotations.backingSegments("主唱[啦啦啦]"),
        )
        assertTrue(LyricAnnotations.hasBacking("主唱【助唱】"))
        assertTrue(LyricAnnotations.hasBacking("[合唱]一起唱"))
    }

    @Test
    fun backingSegments_parenEchoKeywordAndVocal() {
        // 回声复唱
        assertEquals(
            listOf(Segment("我爱你", false), Segment("爱你", true)),
            LyricAnnotations.backingSegments("我爱你（爱你）"),
        )
        // 助唱关键词
        assertEquals(
            listOf(Segment("主唱", false), Segment("和声：啦啦", true)),
            LyricAnnotations.backingSegments("主唱（和声：啦啦）"),
        )
        // 纯语气词哼唱
        assertEquals(
            listOf(Segment("唱歌", false), Segment("啦啦啦", true)),
            LyricAnnotations.backingSegments("唱歌(啦啦啦)"),
        )
        assertTrue(LyricAnnotations.hasBacking("唱歌 (yeah)"))
    }

    @Test
    fun backingSegments_ordinaryBracketsNotMisjudged() {
        // 普通括号备注保留原样、整行一个主唱段
        assertEquals(
            listOf(Segment("晴天（周杰伦）", false)),
            LyricAnnotations.backingSegments("晴天（周杰伦）"),
        )
        assertEquals(
            listOf(Segment("Song (Live版)", false)),
            LyricAnnotations.backingSegments("Song (Live版)"),
        )
        // 段落标签与时间戳不是助唱
        assertFalse(LyricAnnotations.hasBacking("【副歌】唱起来"))
        assertFalse(LyricAnnotations.hasBacking("[Verse 1]唱起来"))
        assertFalse(LyricAnnotations.hasBacking("[00:12.34]唱起来"))
        assertFalse(LyricAnnotations.hasBacking("（副歌）唱起来"))
        // 无标记/空文本
        assertEquals(
            listOf(Segment("普通歌词", false)),
            LyricAnnotations.backingSegments("普通歌词"),
        )
        assertEquals(emptyList<Segment>(), LyricAnnotations.backingSegments(""))
        assertFalse(LyricAnnotations.hasBacking("普通歌词"))
    }

    @Test
    fun backingSegments_mergesAdjacentSameKind() {
        assertEquals(
            listOf(
                Segment("主唱", false),
                Segment("助唱合唱", true),
                Segment("尾", false),
            ),
            LyricAnnotations.backingSegments("主唱【助唱】【合唱】尾"),
        )
    }
}

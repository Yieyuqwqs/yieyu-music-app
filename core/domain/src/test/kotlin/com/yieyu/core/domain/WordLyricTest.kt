package com.yieyu.core.domain

import com.yieyu.core.domain.lyric.WordLyricFormat
import com.yieyu.core.domain.lyric.WordLyricParser
import com.yieyu.core.domain.lyric.withBorrowedWords
import com.yieyu.core.domain.lyric.withInterpolatedWords
import com.yieyu.core.domain.lyric.wordCoverage
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 样本来源（2026-12-14 匿名实测，李宗盛《山丘》）：
 * 网易 id=26598946 的 yrc 原文行、酷狗 hash=b57c9818… 的 fmt=krc 解码原文行；
 * QQ mid=003ryaYw2nWz55 的 qrc 只回密文（标准 3DES 变体解不开），QRC 行按公开
 * 明文格式用同一句的网易时间轴构造，标注为构造样本，不冒充实测。
 */
class WordLyricTest {

    private val yrc = """
        {"t":0,"c":[{"tx":"作词: "},{"tx":"李宗盛"}]}
        [19370,6480](19370,460,0)想(19830,270,0)说(20100,340,0)却(20440,450,0)还(20890,290,0)没(21180,370,0)说(21550,2610,0)的 (24160,400,0)还(24560,320,0)很(24880,970,0)多
        [29450,3130](29450,340,0)攒(29790,230,0)着(30020,170,0)是(30190,210,0)因(30400,420,0)为(30820,290,0)想(31110,290,0)写(31400,230,0)成(31630,950,0)歌
    """.trimIndent()

    private val krc = """
        [id:${'$'}00000000]
        [ti:山丘]
        [19653,2343]<0,253,0>想<253,273,0>说<526,318,0>却<844,366,0>还<1210,271,0>没<1481,447,0>说<1928,415,0>的
        [24451,895]<0,207,0>还<207,304,0>很<511,384,0>多
        [504,1109]<0,181,0>山<181,132,0>丘 <313,145,0>- <458,157,0>李<615,223,0>宗<838,271,0>盛
    """.trimIndent()

    // 构造样本：QRC 明文格式 [行开始,行时长]字(字开始,字时长)…，时间轴取上面网易实测行
    private val qrc = """
        [ti:山丘]
        [19370,6480]想(19370,460)说(19830,270)却(20100,340)还(20440,450)还(24160,400)很(24560,320)多(24880,970)
    """.trimIndent()

    @Test
    fun yrc_realSample_parsesWordsAndSkipsCreditJson() {
        val lyric = WordLyricParser.parse(yrc, WordLyricFormat.YRC)
        assertEquals(2, lyric.lines.size)
        val first = lyric.lines[0]
        assertEquals(19370L, first.timeMs)
        assertEquals("想说却还没说的 还很多", first.text)
        assertEquals(10, first.words.size)
        assertEquals(19370L, first.words[0].startMs)
        assertEquals(460L, first.words[0].durationMs)
        assertEquals("的 ", first.words[6].text)
        assertEquals(24880L, first.words.last().startMs)
    }

    @Test
    fun krc_realSample_offsetsAreLineRelative() {
        val lyric = WordLyricParser.parse(krc, WordLyricFormat.KRC)
        assertEquals(3, lyric.lines.size)
        val first = lyric.lines.first { it.timeMs == 19653L }
        assertEquals("想说却还没说的", first.text)
        assertEquals(19653L, first.words[0].startMs)
        assertEquals(19653L + 1928L, first.words.last().startMs)
        assertEquals(415L, first.words.last().durationMs)
        val credit = lyric.lines.first { it.timeMs == 504L }
        assertEquals("山丘 - 李宗盛", credit.text)
    }

    @Test
    fun qrc_constructedSample_wordTagAfterText() {
        val lyric = WordLyricParser.parse(qrc, WordLyricFormat.QRC)
        assertEquals(1, lyric.lines.size)
        assertEquals("想说却还还很多", lyric.lines[0].text)
        assertEquals(7, lyric.lines[0].words.size)
        assertEquals(24160L, lyric.lines[0].words[4].startMs)
        assertEquals(970L, lyric.lines[0].words.last().durationMs)
    }

    @Test
    fun parse_garbageAndNull_returnEmpty() {
        assertTrue(WordLyricParser.parse(null, WordLyricFormat.YRC).lines.isEmpty())
        assertTrue(WordLyricParser.parse("[ti:x]\nhello", WordLyricFormat.KRC).lines.isEmpty())
        assertTrue(WordLyricParser.parse("[100,200]没有标签", WordLyricFormat.QRC).lines.isEmpty())
    }

    @Test
    fun borrow_realYrcDonor_fillsQqStyleLinesWithShift() {
        // QQ 行级歌词形态：同一句、时间轴整体差 283ms（19653-19370 量级）
        val own = Lyric(
            listOf(
                LyricLine(19653L, "想说却还没说的还很多"),
                LyricLine(29733L, "攒着是因为想写成歌"),
                LyricLine(40000L, "对不上的行"),
            ),
        )
        val donor = WordLyricParser.parse(yrc, WordLyricFormat.YRC)
        val borrowed = own.withBorrowedWords(donor)
        val first = borrowed.lines[0]
        assertEquals(10, first.words.size)
        assertEquals(19653L, first.words[0].startMs)
        assertEquals("想说却还没说的 还很多", first.words.joinToString("") { it.text })
        assertEquals(29733L, borrowed.lines[1].words[0].startMs)
        assertTrue(borrowed.lines[2].words.isEmpty())
    }

    @Test
    fun borrow_splitDonorLines_matchesAcrossLineBoundary() {
        // 酷狗把一句拆两行，借给整行形态的本平台歌词
        val own = Lyric(listOf(LyricLine(19000L, "想说却还没说的还很多")))
        val donor = WordLyricParser.parse(krc, WordLyricFormat.KRC)
        val borrowed = own.withBorrowedWords(donor)
        assertEquals(10, borrowed.lines[0].words.size)
        assertEquals(19000L, borrowed.lines[0].words[0].startMs)
        assertTrue(borrowed.lines[0].words.zipWithNext().all { (a, b) -> b.startMs > a.startMs })
    }

    @Test
    fun borrow_repeatedChorus_consumesDonorInOrder() {
        val donor = WordLyricParser.parse(
            "[0,1000](0,500,0)啦(500,500,0)啦\n[10000,1000](10000,200,0)啦(10200,800,0)啦",
            WordLyricFormat.YRC,
        )
        val own = Lyric(listOf(LyricLine(0L, "啦啦"), LyricLine(10000L, "啦啦")))
        val borrowed = own.withBorrowedWords(donor)
        assertEquals(500L, borrowed.lines[0].words[0].durationMs)
        assertEquals(200L, borrowed.lines[1].words[0].durationMs)
    }

    @Test
    fun interpolate_lineOnly_proportionalMonotonicConcatPreserved() {
        val lyric = Lyric(
            listOf(
                LyricLine(1000L, "想说却还没说的"),
                LyricLine(5000L, "Hello 世界"),
                LyricLine(9000L, "最后一行"),
            ),
        ).withInterpolatedWords()
        val first = lyric.lines[0]
        assertEquals("想说却还没说的", first.words.joinToString("") { it.text })
        assertEquals(1000L, first.words[0].startMs)
        assertTrue(first.words.all { it.durationMs > 0L })
        assertTrue(first.words.zipWithNext().all { (a, b) -> b.startMs == a.endMs })
        assertEquals(5000L, first.words.last().endMs)
        val mixed = lyric.lines[1]
        assertEquals("Hello 世界", mixed.words.joinToString("") { it.text })
        assertEquals("Hello ", mixed.words[0].text)
        assertTrue(lyric.lines[2].words.isNotEmpty())
        assertEquals(1.0, lyric.wordCoverage(), 0.001)
    }

    @Test
    fun interpolate_keepsExistingWordsAndCapsLongGap() {
        val worded = WordLyricParser.parse(yrc, WordLyricFormat.YRC)
        val lyric = Lyric(worded.lines + LyricLine(200000L, "间奏后一句"))
            .withInterpolatedWords()
        assertEquals(worded.lines[0].words, lyric.lines[0].words)
        val tail = lyric.lines.last()
        assertTrue(tail.words.last().endMs - tail.timeMs <= 15000L)
    }
}

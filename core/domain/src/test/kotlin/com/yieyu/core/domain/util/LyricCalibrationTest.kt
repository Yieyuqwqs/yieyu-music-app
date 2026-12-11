package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.LyricWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class LyricCalibrationTest {

    private val lyric = Lyric(
        listOf(
            LyricLine(1_000L, "第一行", words = listOf(LyricWord("第", 1_000L, 300L))),
            LyricLine(3_000L, "第二行"),
            LyricLine(5_000L, "第三行"),
        ),
    )

    @Test
    fun identity_returnsSameLyric() {
        assertSame(lyric, LyricCalibration().applyTo(lyric))
    }

    @Test
    fun globalOffset_shiftsLinesAndWords() {
        val shifted = LyricCalibration(globalOffsetMs = 500L).applyTo(lyric)
        assertEquals(listOf(1_500L, 3_500L, 5_500L), shifted.lines.map { it.timeMs })
        assertEquals(1_500L, shifted.lines[0].words[0].startMs)
        // 原歌词不动（校准工具还要显示原始时间）
        assertEquals(1_000L, lyric.lines[0].timeMs)
    }

    @Test
    fun lineOffset_onlyThatLine_andFingerprintMismatchIgnored() {
        val calibration = LyricCalibration(
            lineOffsetsMs = mapOf(1 to -400L),
            lineCount = 3,
        )
        assertEquals(
            listOf(1_000L, 2_600L, 5_000L),
            calibration.applyTo(lyric).lines.map { it.timeMs },
        )
        // 换了歌词源行数变了：逐行偏移作废，整体偏移保留
        val other = Lyric(listOf(LyricLine(1_000L, "a"), LyricLine(2_000L, "b")))
        val withGlobal = calibration.copy(globalOffsetMs = 100L)
        assertEquals(
            listOf(1_100L, 2_100L),
            withGlobal.applyTo(other).lines.map { it.timeMs },
        )
    }

    @Test
    fun negativeOffset_clampsAtZeroAndStaysMonotonic() {
        val shifted = LyricCalibration(globalOffsetMs = -2_000L).applyTo(lyric)
        assertEquals(listOf(0L, 1_000L, 3_000L), shifted.lines.map { it.timeMs })
        assertEquals(0L, shifted.lines[0].words[0].startMs)
    }

    @Test
    fun encodeDecode_roundTripAndGarbage() {
        val calibration = LyricCalibration(
            globalOffsetMs = -250L,
            lineOffsetsMs = mapOf(2 to 300L, 0 to -100L),
            lineCount = 3,
        )
        assertEquals(calibration.normalized(), LyricCalibration.decode(calibration.encode()))
        assertEquals(LyricCalibration(), LyricCalibration.decode(null))
        assertEquals(LyricCalibration(), LyricCalibration.decode("garbage"))
        // 逐行段是垃圾时只丢逐行，整体偏移仍保留
        assertEquals(
            LyricCalibration(globalOffsetMs = 1L),
            LyricCalibration.decode("1;2;x:y"),
        )
    }

    @Test
    fun clampLineOffset_staysBetweenNeighbours() {
        // 第二行 3000，前一行 1000、后一行 5000，间隔 50
        assertEquals(
            -1_950L,
            LyricCalibration.clampLineOffset(lyric, 1, -9_000L),
        )
        assertEquals(
            1_950L,
            LyricCalibration.clampLineOffset(lyric, 1, 9_000L),
        )
        assertEquals(200L, LyricCalibration.clampLineOffset(lyric, 1, 200L))
        // 第一行不能拖到 0 之前（整体偏移 -500 时下限更严）
        assertEquals(-500L, LyricCalibration.clampLineOffset(lyric, 0, -9_000L, -500L))
    }

    @Test
    fun withLineOffset_zeroClearsAndUpdatesFingerprint() {
        val set = LyricCalibration().withLineOffset(1, 300L, totalLines = 3)
        assertEquals(mapOf(1 to 300L), set.lineOffsetsMs)
        assertEquals(3, set.lineCount)
        val cleared = set.withLineOffset(1, 0L, totalLines = 3)
        assertEquals(LyricCalibration(), cleared)
    }

    @Test
    fun steppedGlobalOffset_stepsClampsAndKeepsLineOffsets() {
        val base = LyricCalibration().withLineOffset(1, 300L, totalLines = 3)
        val stepped = base.steppedGlobalOffset(100L).steppedGlobalOffset(-250L)
        assertEquals(-150L, stepped.globalOffsetMs)
        // 逐行校准不被整体微调冲掉
        assertEquals(mapOf(1 to 300L), stepped.lineOffsetsMs)
        // 钳在 ±MAX，不越界
        assertEquals(
            LyricCalibration.MAX_OFFSET_MS,
            base.steppedGlobalOffset(Long.MAX_VALUE / 2).globalOffsetMs,
        )
        assertEquals(
            -LyricCalibration.MAX_OFFSET_MS,
            LyricCalibration(globalOffsetMs = -LyricCalibration.MAX_OFFSET_MS)
                .steppedGlobalOffset(-100L).globalOffsetMs,
        )
    }
}

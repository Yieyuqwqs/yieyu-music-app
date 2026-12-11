package com.yieyu.core.domain

import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.util.LyricVideoPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricVideoPlanTest {

    private val lines = (0 until 20).map { LyricLine(it * 5_000L, "第${it}行") }

    @Test
    fun plan_clampsToOptionDuration() {
        val segment = LyricVideoPlan.plan(lines, startLineIndex = 2, durationSec = 15, songDurationMs = 200_000L)!!
        assertEquals(10_000L, segment.startMs)
        assertEquals(15_000L, segment.durationMs)
        // 行时间换算为片段内偏移
        assertEquals(0L, segment.lines.first().timeMs)
        assertTrue(segment.lines.all { it.timeMs < segment.durationMs })
        assertEquals(15 * LyricVideoPlan.FPS, segment.frameCount)
    }

    @Test
    fun plan_clampsToSongEndHonestly() {
        // 末行在 95 秒、收尾留 4 秒到 99 秒；歌 98 秒就结束，歌曲终点先钳住
        val segment = LyricVideoPlan.plan(lines, startLineIndex = 19, durationSec = 60, songDurationMs = 98_000L)!!
        assertEquals(3_000L, segment.durationMs)
        // 歌比收尾长时由末行 + 收尾钳住，不拿尾奏凑满 60 秒
        val tailBound = LyricVideoPlan.plan(lines, startLineIndex = 19, durationSec = 60, songDurationMs = 100_000L)!!
        assertEquals(4_000L, tailBound.durationMs)
    }

    @Test
    fun plan_toEndCappedAtMax() {
        val segment = LyricVideoPlan.plan(lines, startLineIndex = 0, durationSec = 0, songDurationMs = 0L)!!
        assertEquals(LyricVideoPlan.MAX_DURATION_MS, segment.durationMs)
    }

    @Test
    fun plan_rejectsImpossible() {
        assertNull(LyricVideoPlan.plan(emptyList(), 0, 15, 100_000L))
        assertNull(LyricVideoPlan.plan(lines, 99, 15, 100_000L))
        // 起始行已在歌尾之后：剩余不足最短时长
        assertNull(LyricVideoPlan.plan(lines, 19, 15, 96_000L))
    }

    @Test
    fun segment_frameMath() {
        val segment = LyricVideoPlan.plan(lines, 0, 30, 200_000L)!!
        assertEquals(0L, segment.framePtsUs(0))
        assertEquals(1_000_000L, segment.framePtsUs(LyricVideoPlan.FPS))
        assertEquals(0, segment.activeLineIndexAt(0L))
        assertEquals(1, segment.activeLineIndexAt(5_000L))
        assertEquals(0.5f, segment.progressAt(15_000L), 0.001f)
        assertEquals(1f, segment.progressAt(999_999L), 0.001f)
    }
}

package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.LyricLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmotionCurveTest {

    @Test
    fun scoreOf_brightAndSadWords_oppositeValence() {
        val bright = EmotionCurve.scoreOf("阳光下我们快乐地跳舞")
        val sad = EmotionCurve.scoreOf("眼泪和孤独的夜里哭泣")
        assertTrue("明亮词效价应为正：${bright.valence}", bright.valence > 0.3f)
        assertTrue("低沉词效价应为负：${sad.valence}", sad.valence < -0.3f)
        assertTrue(bright.hits >= 3)
        assertTrue(sad.hits >= 3)
    }

    @Test
    fun scoreOf_negation_flipsValence() {
        val plain = EmotionCurve.scoreOf("我很快乐")
        val negated = EmotionCurve.scoreOf("我不快乐")
        assertTrue(plain.valence > 0f)
        assertTrue("否定后效价应翻负：${negated.valence}", negated.valence < 0f)
    }

    @Test
    fun scoreOf_noKeywords_neutral() {
        val score = EmotionCurve.scoreOf("啦啦啦嗯嗯嗯")
        assertEquals(0, score.hits)
        assertEquals(0f, score.valence, 0.001f)
    }

    @Test
    fun buildInputs_segmentsAndCoverage() {
        val lines = (0 until 24).map { i ->
            LyricLine(
                timeMs = i * 10_000L,
                text = if (i in 14..18) "燃烧吧狂欢的夜晚！" else "安静地走过街道",
            )
        }
        val inputs = EmotionCurve.buildInputs(
            lines = lines,
            durationMs = 240_000L,
            waveformPeaks = FloatArray(240) { 0.6f },
        )
        assertEquals(24, inputs.segments.size)
        assertEquals(1f, inputs.lyricCoverage, 0.01f)
        // 高潮段唤醒应明显高于平静段
        assertTrue(
            "高潮段唤醒 ${inputs.segments[16].arousal} 应高于平静段 " +
                "${inputs.segments[2].arousal}",
            inputs.segments[16].arousal > inputs.segments[2].arousal + 0.2f,
        )
        // 有波形时能量已知
        assertTrue(inputs.segments.all { it.energy in 0f..1f })
        assertEquals(140_000L, inputs.segments[14].startMs)
    }

    @Test
    fun buildInputs_noWaveform_energyUnknown() {
        val inputs = EmotionCurve.buildInputs(
            lines = listOf(LyricLine(0L, "快乐")),
            durationMs = 180_000L,
            waveformPeaks = FloatArray(0),
        )
        assertTrue("无波形能量应全未知 -1", inputs.segments.all { it.energy == -1f })
        assertTrue(inputs.lyricCoverage < 0.2f)
    }

    @Test
    fun buildInputs_partialWaveform_unknownTail() {
        val peaks = FloatArray(100) { if (it < 50) 0.5f else -1f }
        val inputs = EmotionCurve.buildInputs(
            lines = emptyList(),
            durationMs = 200_000L,
            waveformPeaks = peaks,
        )
        assertTrue(inputs.segments.first().energy >= 0f)
        assertEquals(-1f, inputs.segments.last().energy, 0.001f)
        assertEquals(0f, inputs.lyricCoverage, 0.001f)
    }
}

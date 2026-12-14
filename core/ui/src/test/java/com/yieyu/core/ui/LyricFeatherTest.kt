package com.yieyu.core.ui

import androidx.compose.ui.graphics.Color
import com.yieyu.core.domain.lyric.lyricFeatherFactor
import com.yieyu.core.domain.lyric.lyricFeatherHalfWidthPx
import com.yieyu.core.domain.lyric.lyricGraphemes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 逐字扫光羽化纯数学（借坤音 mask 法）：字形簇不切碎、
 * 羽化半宽默认字号/14 且首字放宽尾字收窄、覆盖率渐变
 * 连续无硬切。量宽接线与缓存由 Python 守卫钉住，
 * 真机手感以夜雨验收为准。
 */
class LyricFeatherTest {

    @Test
    fun graphemes_neverSplitClusters() {
        assertEquals(
            listOf("你", "好", "世", "界"),
            lyricGraphemes("你好世界").map { it.text },
        )
        // ZWJ 家族、组合重音、国旗对、肤色修饰各为一个字形簇
        assertEquals(3, lyricGraphemes("a👨‍👩‍👧b").size)
        assertEquals(2, lyricGraphemes("éx").size)
        assertEquals(2, lyricGraphemes("🇨🇳a").size)
        assertEquals(2, lyricGraphemes("👍🏽!").size)
        assertEquals(0, lyricGraphemes("").size)
        // 起始下标与原文对齐（助唱范围判定靠它）
        val clusters = lyricGraphemes("a👨‍👩‍👧b")
        assertEquals(listOf(0, 1, 9), clusters.map { it.startOffset })
    }

    @Test
    fun featherHalfWidth_defaultIsFontOver14WithEdgeFactors() {
        // 默认档（羽化宽度 50%）半宽 = 字号/14 ≈ 0.071em
        assertEquals(2f, lyricFeatherHalfWidthPx(28f, 0.5f, 1, 4), 0.001f)
        // 首字放宽 1.5 倍、尾字收窄 0.5 倍、单字形不放宽不收窄
        assertEquals(3f, lyricFeatherHalfWidthPx(28f, 0.5f, 0, 4), 0.001f)
        assertEquals(1f, lyricFeatherHalfWidthPx(28f, 0.5f, 3, 4), 0.001f)
        assertEquals(2f, lyricFeatherHalfWidthPx(28f, 0.5f, 0, 1), 0.001f)
        // 羽化关（宽度 0%）半宽为 0，退回覆盖率硬边
        assertEquals(0f, lyricFeatherHalfWidthPx(28f, 0f, 1, 4), 0.001f)
        // 宽度拉满（100%）半宽翻倍
        assertEquals(4f, lyricFeatherHalfWidthPx(28f, 1f, 1, 4), 0.001f)
    }

    @Test
    fun featherFactor_coverageGradientNoHardCut() {
        // 字形跨度 [50,78]、半宽 2：边界在中心半亮，窗外恒 0/1
        assertEquals(0.5f, lyricFeatherFactor(50f, 28f, 64f, 2f), 0.001f)
        assertEquals(0f, lyricFeatherFactor(50f, 28f, 47.9f, 2f), 0.001f)
        assertEquals(1f, lyricFeatherFactor(50f, 28f, 80.1f, 2f), 0.001f)
        // 相邻字形在边界到达前半宽内微微预亮（羽化溢出）
        val prelit = lyricFeatherFactor(78f, 28f, 78f, 2f)
        assertTrue(prelit > 0f && prelit < 0.05f)
        // 边界扫过字形时连续单调、无阶跃跳变
        val factors = (0..72).map { step ->
            lyricFeatherFactor(50f, 28f, 46f + step * 0.5f, 2f)
        }
        assertTrue(factors.zipWithNext().all { (a, b) -> b >= a })
        assertTrue(factors.zipWithNext().maxOf { (a, b) -> b - a } < 0.05f)
        // 羽化关：覆盖率即边界在字形内比例，中点半亮不整字跳
        assertEquals(0.5f, lyricFeatherFactor(50f, 28f, 64f, 0f), 0.001f)
        assertEquals(0f, lyricFeatherFactor(50f, 28f, 50f, 0f), 0.001f)
        assertEquals(1f, lyricFeatherFactor(50f, 28f, 78f, 0f), 0.001f)
    }

    @Test
    fun wordedText_graphemeSpansKeepEmojiWhole() {
        val words = listOf(LyricWordUi("a👨‍👩‍👧b", startMs = 0L, durationMs = 900L))
        val text = wordedText(
            words,
            positionMs = 450L,
            active = Color.White,
            dim = Color.Black,
            featherWidthFraction = 0.5f,
        )
        assertEquals("a👨‍👩‍👧b", text.text)
        // 三个字形簇三个 span，emoji 不被逐字符切碎上色
        assertEquals(3, text.spanStyles.size)
        assertEquals(
            listOf(0 to 1, 1 to 9, 9 to 10),
            text.spanStyles.map { it.start to it.end },
        )
    }
}

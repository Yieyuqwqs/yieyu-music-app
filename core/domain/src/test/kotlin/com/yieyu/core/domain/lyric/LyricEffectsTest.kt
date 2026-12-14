package com.yieyu.core.domain.lyric

import com.yieyu.core.domain.codec.ThemeSettingsCodec
import com.yieyu.core.domain.model.LyricAnchorBasis
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.model.lyricEffects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LyricEffects 值对象收口：ThemeSettings.lyricEffects() 唯一派生，
 * 不新增存储键（锚点口径除外，schema 演进）；沉浸/歌词窗/迷你条
 * 只读它，桌面歌词共用羽化数学但颜色存储独立。
 */
class LyricEffectsTest {

    @Test
    fun defaults_originalCenterAnchorAndFeatherHalf() {
        val effects = ThemeSettings().lyricEffects()
        // 行为变更：锚点落点默认原文行中心，整块中心保留为设置选项
        assertEquals(LyricAnchorBasis.ORIGINAL_CENTER, effects.anchorBasis)
        assertTrue(effects.animationEnabled)
        assertTrue(effects.depthBlurEnabled)
        assertEquals(0.5f, effects.featherFraction, 0.001f)
        assertFalse(effects.waveEnabled)
        assertTrue(effects.rippleEnabled)
        assertNull(effects.sungColorArgb)
        assertNull(effects.unsungColorArgb)
    }

    @Test
    fun masterSwitch_gatesDepthBlurWaveAndRippleOnly() {
        val effects = ThemeSettings(
            lyricAnimationEnabled = false,
            lyricDepthBlurEnabled = true,
            lyricWordWaveEnabled = true,
            lyricStaggerScrollEnabled = true,
            lyricWordFeatherEnabled = true,
            lyricWordFeatherWidthPercent = 80f,
            lyricBrowseClearEnabled = true,
        ).lyricEffects()
        assertFalse(effects.animationEnabled)
        assertFalse(effects.depthBlurEnabled)
        assertFalse(effects.waveEnabled)
        assertFalse(effects.rippleEnabled)
        // 羽化/浏览清晰不随总开关关（与既有三面行为一致，不偷偷改行为）；
        // 交错原始开关保留，锚点列以 animationEnabled 决定是否动画
        assertEquals(0.8f, effects.featherFraction, 0.001f)
        assertTrue(effects.browseClearEnabled)
        assertTrue(effects.staggerEnabled)
    }

    @Test
    fun featherOff_fractionZeroHardEdge() {
        val effects = ThemeSettings(
            lyricWordFeatherEnabled = false,
            lyricWordFeatherWidthPercent = 80f,
        ).lyricEffects()
        assertEquals(0f, effects.featherFraction, 0.001f)
    }

    @Test
    fun userColorsAndMotionValues_passThrough() {
        val effects = ThemeSettings(
            lyricSungColorArgb = 0xFFFFC94D.toInt(),
            lyricUnsungColorArgb = 0xFF9E9E9E.toInt(),
            lyricScrollDurationMs = 900,
            lyricStaggerDelayMs = 120,
            lyricBlurDistanceLines = 7,
            lyricDepthBlurMaxDp = 16f,
            lyricDepthBlurFalloff = 0.7f,
            lyricAnimationIntensity = 0.6f,
            lyricAnchorBasis = LyricAnchorBasis.BLOCK_CENTER,
        ).lyricEffects()
        assertEquals(0xFFFFC94D.toInt(), effects.sungColorArgb)
        assertEquals(0xFF9E9E9E.toInt(), effects.unsungColorArgb)
        assertEquals(900, effects.scrollDurationMs)
        assertEquals(120, effects.staggerDelayMs)
        assertEquals(7, effects.blurDistanceLines)
        assertEquals(16f, effects.depthBlurMaxDp, 0.001f)
        assertEquals(0.7f, effects.depthBlurFalloff, 0.001f)
        assertEquals(0.6f, effects.intensity, 0.001f)
        assertEquals(LyricAnchorBasis.BLOCK_CENTER, effects.anchorBasis)
    }

    @Test
    fun anchorBasis_oldDataDefaultsAndRoundTrip() {
        // 旧备份/旧设置没有 lyricAnchorBasis 键：可读，回退原文中心默认
        val old = ThemeSettingsCodec.decode("schemaVersion=14\nblurRadiusDp=10")
        assertEquals(LyricAnchorBasis.ORIGINAL_CENTER, old.lyricAnchorBasis)
        assertEquals(ThemeSettings.CURRENT_SCHEMA_VERSION, old.schemaVersion)
        // 整块中心选项落盘往返不丢
        val settings = ThemeSettings(lyricAnchorBasis = LyricAnchorBasis.BLOCK_CENTER)
        val decoded = ThemeSettingsCodec.decode(ThemeSettingsCodec.encode(settings))
        assertEquals(LyricAnchorBasis.BLOCK_CENTER, decoded.lyricAnchorBasis)
        // 不认识的值回退默认，不崩不丢整份设置
        val unknown = ThemeSettingsCodec.decode("lyricAnchorBasis=NOPE")
        assertEquals(LyricAnchorBasis.ORIGINAL_CENTER, unknown.lyricAnchorBasis)
    }

    @Test
    fun graphemes_neverSplitSurrogateZwjFlagOrSkinTone() {
        // 桌面歌词共用字形簇：代理对/ZWJ 链/国旗/肤色永不切碎
        assertEquals(listOf("a", "😀", "b"), lyricGraphemes("a😀b").map { it.text })
        assertEquals(1, lyricGraphemes("👨‍👩‍👧").size)
        assertEquals(1, lyricGraphemes("🇨🇳").size)
        assertEquals(1, lyricGraphemes("👍🏽").size)
        assertEquals(listOf("夜", "雨"), lyricGraphemes("夜雨").map { it.text })
        // startOffset 为全文 UTF-16 下标，span 落点不漂移
        val clusters = lyricGraphemes("a😀b")
        assertEquals(listOf(0, 1, 3), clusters.map { it.startOffset })
    }

    @Test
    fun featherFactor_boundaryGradualNotHardCut() {
        // 边界未到恒 0、越过恒 1、中点半亮；羽化半宽让相邻字形预亮
        val half = lyricFeatherHalfWidthPx(28f, 0.5f, indexInWord = 1, graphemeCount = 3)
        assertEquals(2f, half, 0.001f)
        assertEquals(0f, lyricFeatherFactor(10f, 10f, 0f, half), 0.001f)
        assertEquals(1f, lyricFeatherFactor(10f, 10f, 30f, half), 0.001f)
        assertEquals(0.5f, lyricFeatherFactor(10f, 10f, 15f, half), 0.001f)
        val prelit = lyricFeatherFactor(20f, 10f, 19f, half)
        assertTrue(prelit > 0f && prelit < 0.5f)
        // 羽化关（fraction=0）：半宽 0，覆盖率仍按字形内进度平滑
        assertEquals(
            0f,
            lyricFeatherHalfWidthPx(28f, 0f, indexInWord = 1, graphemeCount = 3),
            0.001f,
        )
    }
}

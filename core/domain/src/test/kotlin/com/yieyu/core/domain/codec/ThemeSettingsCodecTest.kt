package com.yieyu.core.domain.codec

import com.yieyu.core.domain.model.CoverStyle
import com.yieyu.core.domain.model.LyricFontFamily
import com.yieyu.core.domain.model.SpectrumStyle
import com.yieyu.core.domain.model.ThemeSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeSettingsCodecTest {

    @Test
    fun roundTrip_keepsAllFields() {
        val settings = ThemeSettings(
            backgroundImagePath = "/data/user/0/com.yieyu.musicplayer/files/theme/bg=1.jpg",
            blurRadiusDp = 24f,
            scrimAlpha = 0.6f,
            glassAlpha = 0.4f,
            glassBlurRadiusDp = 26f,
            accentArgb = 0xFFC0492F.toInt(),
            darkText = true,
            lyricAnimationEnabled = false,
            lyricAnimationIntensity = 0.6f,
            lyricDepthBlurEnabled = false,
            lyricDepthBlurMaxDp = 16f,
            lyricDepthBlurFalloff = 0.7f,
            lyricFontFamily = LyricFontFamily.SERIF,
            lyricFontSizeSp = 23f,
            lyricLineSpacing = 1.7f,
            coverStyle = CoverStyle.VINYL,
            spectrumStyle = SpectrumStyle.PARTICLES,
            backgroundFocusX = 0.25f,
            backgroundFocusY = 0.8f,
            backgroundZoom = 1.6f,
            backgroundDriftEnabled = true,
        )
        assertEquals(settings, ThemeSettingsCodec.decode(ThemeSettingsCodec.encode(settings)))
    }

    @Test
    fun decode_blank_returnsStartingValues() {
        assertEquals(ThemeSettings(), ThemeSettingsCodec.decode(null))
        assertEquals(ThemeSettings(), ThemeSettingsCodec.decode(""))
        assertEquals(ThemeSettings(), ThemeSettingsCodec.decode("  \n "))
    }

    @Test
    fun decode_unknownKeysAndBadValues_areSkippedNotFatal() {
        val decoded = ThemeSettingsCodec.decode(
            """
            futureField=whatever
            blurRadiusDp=not-a-number
            scrimAlpha=0.5
            garbage line without equals
            darkText=yes
            """.trimIndent(),
        )
        assertEquals(ThemeSettings.DEFAULT_BLUR_DP, decoded.blurRadiusDp)
        assertEquals(0.5f, decoded.scrimAlpha)
        assertEquals(false, decoded.darkText)
    }

    @Test
    fun decode_clampsOutOfRangeValues() {
        val decoded = ThemeSettingsCodec.decode(
            "blurRadiusDp=999\nscrimAlpha=0\nglassAlpha=-1" +
                "\nlyricDepthBlurMaxDp=999\nlyricDepthBlurFalloff=5",
        )
        assertEquals(ThemeSettings.MAX_BLUR_DP, decoded.blurRadiusDp)
        // 遮罩下限：滑到 0 也不能让文字对比度裸奔
        assertEquals(ThemeSettings.MIN_SCRIM_ALPHA, decoded.scrimAlpha)
        assertEquals(ThemeSettings.MIN_GLASS_ALPHA, decoded.glassAlpha)
        assertEquals(ThemeSettings.MAX_LYRIC_DEPTH_BLUR_DP, decoded.lyricDepthBlurMaxDp)
        assertEquals(1f, decoded.lyricDepthBlurFalloff)
    }

    @Test
    fun decode_oldDataWithoutDepthBlurFields_usesStartingValues() {
        // v1 数据没有景深模糊字段：回退起始参数，不整份丢弃
        val decoded = ThemeSettingsCodec.decode("schemaVersion=1\nblurRadiusDp=10")
        assertEquals(10f, decoded.blurRadiusDp)
        assertEquals(true, decoded.lyricDepthBlurEnabled)
        assertEquals(
            ThemeSettings.DEFAULT_LYRIC_DEPTH_BLUR_MAX_DP,
            decoded.lyricDepthBlurMaxDp,
        )
        assertEquals(
            ThemeSettings.DEFAULT_LYRIC_DEPTH_BLUR_FALLOFF,
            decoded.lyricDepthBlurFalloff,
        )
        assertEquals(ThemeSettings.CURRENT_SCHEMA_VERSION, decoded.schemaVersion)
    }

    @Test
    fun decode_nanFallsBack() {
        val decoded = ThemeSettingsCodec.decode(
            "blurRadiusDp=NaN\nscrimAlpha=Infinity" +
                "\nlyricDepthBlurMaxDp=NaN\nlyricDepthBlurFalloff=-Infinity",
        )
        assertEquals(ThemeSettings.DEFAULT_BLUR_DP, decoded.blurRadiusDp)
        assertEquals(ThemeSettings.DEFAULT_SCRIM_ALPHA, decoded.scrimAlpha)
        assertEquals(
            ThemeSettings.DEFAULT_LYRIC_DEPTH_BLUR_MAX_DP,
            decoded.lyricDepthBlurMaxDp,
        )
        assertEquals(
            ThemeSettings.DEFAULT_LYRIC_DEPTH_BLUR_FALLOFF,
            decoded.lyricDepthBlurFalloff,
        )
    }

    @Test
    fun decode_oldDataWithoutLyricFontFields_usesStartingValues() {
        // v2 数据没有歌词字体字段：回退起始参数并升到当前 schema
        val decoded = ThemeSettingsCodec.decode("schemaVersion=2\nblurRadiusDp=10")
        assertEquals(LyricFontFamily.DEFAULT, decoded.lyricFontFamily)
        assertEquals(ThemeSettings.DEFAULT_LYRIC_FONT_SIZE_SP, decoded.lyricFontSizeSp)
        assertEquals(ThemeSettings.DEFAULT_LYRIC_LINE_SPACING, decoded.lyricLineSpacing)
        assertEquals(ThemeSettings.CURRENT_SCHEMA_VERSION, decoded.schemaVersion)
    }

    @Test
    fun decode_unknownLyricFontFamily_fallsBackToDefault() {
        val decoded = ThemeSettingsCodec.decode(
            "lyricFontFamily=FUTURE_FONT\nlyricFontSizeSp=999\nlyricLineSpacing=0.1",
        )
        assertEquals(LyricFontFamily.DEFAULT, decoded.lyricFontFamily)
        assertEquals(ThemeSettings.MAX_LYRIC_FONT_SIZE_SP, decoded.lyricFontSizeSp)
        assertEquals(ThemeSettings.MIN_LYRIC_LINE_SPACING, decoded.lyricLineSpacing)
    }

    @Test
    fun decode_oldDataWithoutAppearanceV5Fields_usesStartingValues() {
        // v4 数据没有封面形态/频谱/背景焦点字段：回退起始参数并升到当前 schema
        val decoded = ThemeSettingsCodec.decode("schemaVersion=4\nblurRadiusDp=10")
        assertEquals(CoverStyle.LARGE, decoded.coverStyle)
        assertEquals(SpectrumStyle.BARS, decoded.spectrumStyle)
        assertEquals(ThemeSettings.DEFAULT_BACKGROUND_FOCUS, decoded.backgroundFocusX)
        assertEquals(ThemeSettings.DEFAULT_BACKGROUND_FOCUS, decoded.backgroundFocusY)
        assertEquals(ThemeSettings.DEFAULT_BACKGROUND_ZOOM, decoded.backgroundZoom)
        assertEquals(false, decoded.backgroundDriftEnabled)
        assertEquals(ThemeSettings.CURRENT_SCHEMA_VERSION, decoded.schemaVersion)
    }

    @Test
    fun decode_unknownCoverAndSpectrumStyle_fallBackAndClampFocusZoom() {
        val decoded = ThemeSettingsCodec.decode(
            "coverStyle=FUTURE\nspectrumStyle=FUTURE" +
                "\nbackgroundFocusX=2\nbackgroundFocusY=-1\nbackgroundZoom=99",
        )
        assertEquals(CoverStyle.LARGE, decoded.coverStyle)
        assertEquals(SpectrumStyle.BARS, decoded.spectrumStyle)
        assertEquals(1f, decoded.backgroundFocusX)
        assertEquals(0f, decoded.backgroundFocusY)
        assertEquals(ThemeSettings.MAX_BACKGROUND_ZOOM, decoded.backgroundZoom)
        // 封面形态点按循环：大图→黑胶→纯歌词→大图
        assertEquals(CoverStyle.VINYL, CoverStyle.LARGE.next())
        assertEquals(CoverStyle.LYRICS_ONLY, CoverStyle.VINYL.next())
        assertEquals(CoverStyle.LARGE, CoverStyle.LYRICS_ONLY.next())
    }

    @Test
    fun normalized_forcesOpaqueAccentAndDropsBlankPath() {
        val normalized = ThemeSettings(
            backgroundImagePath = "  ",
            accentArgb = 0x003D5A80,
        ).normalized()
        assertNull(normalized.backgroundImagePath)
        assertEquals(0xFF3D5A80.toInt(), normalized.accentArgb)
        assertTrue(normalized.schemaVersion == ThemeSettings.CURRENT_SCHEMA_VERSION)
    }
}

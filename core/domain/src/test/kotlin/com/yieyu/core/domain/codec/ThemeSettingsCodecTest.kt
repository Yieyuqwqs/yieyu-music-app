package com.yieyu.core.domain.codec

import com.yieyu.core.domain.model.AppFont
import com.yieyu.core.domain.model.CoverStyle
import com.yieyu.core.domain.model.LyricCenterBasis
import com.yieyu.core.domain.model.LyricCenterReference
import com.yieyu.core.domain.model.LyricFontFamily
import com.yieyu.core.domain.model.LyricFuriganaMode
import com.yieyu.core.domain.model.LyricLineKind
import com.yieyu.core.domain.model.SpectrumStyle
import com.yieyu.core.domain.model.TextMode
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
            textMode = TextMode.DARK,
            appFont = AppFont.LXGW_WENKAI,
            backgroundLuminance = 0.72f,
            backgroundLuminanceLow = 0.08f,
            backgroundLuminanceHigh = 0.91f,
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
            beatPulseEnabled = false,
            backgroundFocusX = 0.25f,
            backgroundFocusY = 0.8f,
            backgroundZoom = 1.6f,
            backgroundDriftEnabled = true,
            miniPlayerLyricEnabled = false,
        )
        assertEquals(settings, ThemeSettingsCodec.decode(ThemeSettingsCodec.encode(settings)))
    }

    @Test
    fun decode_oldDataWithoutMiniPlayerLyric_defaultsOn() {
        // v7 及更早没有迷你歌词开关：默认开并升到当前 schema
        val decoded = ThemeSettingsCodec.decode("schemaVersion=7\nblurRadiusDp=10")
        assertEquals(true, decoded.miniPlayerLyricEnabled)
        assertEquals(ThemeSettings.CURRENT_SCHEMA_VERSION, decoded.schemaVersion)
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
        assertEquals(true, decoded.darkText) // 坏值回退首开纯白默认深字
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

    @Test
    fun decode_legacyWithoutTextMode_defaultsToAutoBackground() {
        val decoded = ThemeSettingsCodec.decode("schemaVersion=5\ndarkText=true")
        assertEquals(TextMode.AUTO_BACKGROUND, decoded.textMode)
        assertEquals(AppFont.SYSTEM, decoded.appFont)
        assertNull(decoded.backgroundLuminance)
    }

    @Test
    fun effectiveDarkText_autoFollowsBackgroundLuminance() {
        // 浅色雪景图（平均亮度高）-> 深色文字；深色图 -> 浅色文字
        assertTrue(ThemeSettings(backgroundLuminance = 0.72f).effectiveDarkText)
        assertTrue(!ThemeSettings(backgroundLuminance = 0.05f).effectiveDarkText)
        // 无采样回退手动偏好；手动档无视亮度
        assertTrue(ThemeSettings(darkText = true).effectiveDarkText)
        assertTrue(
            ThemeSettings(textMode = TextMode.DARK, backgroundLuminance = 0.05f)
                .effectiveDarkText,
        )
        assertTrue(
            !ThemeSettings(textMode = TextMode.LIGHT, backgroundLuminance = 0.9f)
                .effectiveDarkText,
        )
    }

    @Test
    fun requiredScrim_coversWorstRegion() {
        // 浅图但有深色亭子（p10=0.08）：白色遮罩至少把暗区抬到目标亮度
        val light = ThemeSettings(
            backgroundLuminance = 0.72f,
            backgroundLuminanceLow = 0.08f,
            backgroundLuminanceHigh = 0.91f,
        )
        val required = light.requiredScrimAlpha()
        assertTrue(required > 0.25f)
        val blended = (1 - required) * 0.08f + required * 1f
        assertTrue(blended >= ThemeSettings.TARGET_LIGHT_LUMINANCE - 0.001f)
        // 深图有亮区（p90=0.85）：黑色遮罩把亮区压到目标以下
        val dark = ThemeSettings(
            backgroundLuminance = 0.05f,
            backgroundLuminanceLow = 0.01f,
            backgroundLuminanceHigh = 0.85f,
        )
        val requiredDark = dark.requiredScrimAlpha()
        assertTrue((1 - requiredDark) * 0.85f <= ThemeSettings.TARGET_DARK_LUMINANCE + 0.001f)
        // 无采样不强加遮罩
        assertEquals(0f, ThemeSettings().requiredScrimAlpha(), 0.0001f)
    }

    @Test
    fun lyricDisplayToggles_roundTripAndOldDataDefaults() {
        val settings = ThemeSettings(
            lyricTranslationEnabled = false,
            lyricRomaEnabled = false,
            lyricPinyinEnabled = true,
            lyricDuetEnabled = true,
        )
        val decoded = ThemeSettingsCodec.decode(ThemeSettingsCodec.encode(settings))
        assertEquals(false, decoded.lyricTranslationEnabled)
        assertEquals(false, decoded.lyricRomaEnabled)
        assertEquals(true, decoded.lyricPinyinEnabled)
        assertEquals(true, decoded.lyricDuetEnabled)
        // 旧数据没有这四行：译文/罗马音默认开，拼音/双色默认关
        val old = ThemeSettingsCodec.decode("schemaVersion=8\naccentArgb=-16777216")
        assertEquals(true, old.lyricTranslationEnabled)
        assertEquals(true, old.lyricRomaEnabled)
        assertEquals(false, old.lyricPinyinEnabled)
        assertEquals(false, old.lyricDuetEnabled)
    }

    @Test
    fun playerVideoWallpaper_roundTripAndOldDataDefaultsOn() {
        // 关掉后必须落盘记住；旧数据（v9 及更早）没有这一行默认开，
        // 升级后播放页立刻能透出已设的视频壁纸，不用用户再去找开关
        val off = ThemeSettings(playerVideoWallpaperEnabled = false)
        assertEquals(
            false,
            ThemeSettingsCodec.decode(ThemeSettingsCodec.encode(off))
                .playerVideoWallpaperEnabled,
        )
        val old = ThemeSettingsCodec.decode("schemaVersion=9\nblurRadiusDp=10")
        assertEquals(true, old.playerVideoWallpaperEnabled)
        assertEquals(ThemeSettings.CURRENT_SCHEMA_VERSION, old.schemaVersion)
    }

    @Test
    fun lyricDisplaySettingsV11_roundTrip() {
        val settings = ThemeSettings(
            lyricOriginalEnabled = false,
            lyricLineOrder = listOf(
                LyricLineKind.ROMA,
                LyricLineKind.ORIGINAL,
                LyricLineKind.TRANSLATION,
            ),
            lyricDoubleTapToggleEnabled = false,
            lyricFuriganaMode = LyricFuriganaMode.BELOW,
            lyricBackingMarkerEnabled = true,
            lyricCenterBasis = LyricCenterBasis.LYRIC_AREA,
            lyricCenterReference = LyricCenterReference.LYRIC_AREA,
            lyricCenterOffsetPercent = -12.5f,
            lyricWordFeatherEnabled = false,
            lyricWordFeatherWidthPercent = 80f,
            lyricWordWaveEnabled = true,
            lyricStaggerScrollEnabled = false,
            lyricScrollDurationMs = 900,
            lyricStaggerDelayMs = 120,
            lyricBlurDistanceLines = 7,
            lyricBrowseClearEnabled = false,
            lyricSungColorArgb = 0xFF7DD3FC.toInt(),
            lyricUnsungColorArgb = 0xFF9E9E9E.toInt(),
        )
        assertEquals(
            settings,
            ThemeSettingsCodec.decode(ThemeSettingsCodec.encode(settings)),
        )
        assertEquals(15, ThemeSettings.CURRENT_SCHEMA_VERSION)
    }

    @Test
    fun lyricDisplaySettingsV11_oldDataDefaults() {
        // v10 数据没有歌词显示设置组：逐项回退默认并升到 v11
        val old = ThemeSettingsCodec.decode("schemaVersion=10\nblurRadiusDp=10")
        assertEquals(15, old.schemaVersion)
        assertEquals(null, old.lyricSungColorArgb)
        assertEquals(null, old.lyricUnsungColorArgb)
        assertEquals(true, old.lyricOriginalEnabled)
        assertEquals(LyricLineKind.entries, old.lyricLineOrder)
        assertEquals(true, old.lyricDoubleTapToggleEnabled)
        assertEquals(LyricFuriganaMode.OFF, old.lyricFuriganaMode)
        assertEquals(false, old.lyricBackingMarkerEnabled)
        assertEquals(LyricCenterBasis.SCREEN, old.lyricCenterBasis)
        assertEquals(LyricCenterReference.APP_WINDOW, old.lyricCenterReference)
        assertEquals(0f, old.lyricCenterOffsetPercent)
        assertEquals(true, old.lyricWordFeatherEnabled)
        assertEquals(50f, old.lyricWordFeatherWidthPercent)
        assertEquals(false, old.lyricWordWaveEnabled)
        assertEquals(true, old.lyricStaggerScrollEnabled)
        assertEquals(600, old.lyricScrollDurationMs)
        assertEquals(50, old.lyricStaggerDelayMs)
        assertEquals(4, old.lyricBlurDistanceLines)
        assertEquals(true, old.lyricBrowseClearEnabled)
    }

    @Test
    fun lyricDisplaySettingsV11_clampsDedupsAndFallsBack() {
        val decoded = ThemeSettingsCodec.decode(
            "lyricLineOrder=ROMA,ROMA,FUTURE,ORIGINAL" +
                "\nlyricFuriganaMode=FUTURE" +
                "\nlyricCenterBasis=FUTURE" +
                "\nlyricCenterReference=FUTURE" +
                "\nlyricCenterOffsetPercent=999" +
                "\nlyricWordFeatherWidthPercent=-5" +
                "\nlyricScrollDurationMs=99999" +
                "\nlyricStaggerDelayMs=-1" +
                "\nlyricBlurDistanceLines=99",
        )
        // 去重保序 + 缺失种类补末尾；未知种类丢弃
        assertEquals(
            listOf(
                LyricLineKind.ROMA,
                LyricLineKind.ORIGINAL,
                LyricLineKind.TRANSLATION,
            ),
            decoded.lyricLineOrder,
        )
        assertEquals(LyricFuriganaMode.OFF, decoded.lyricFuriganaMode)
        assertEquals(LyricCenterBasis.SCREEN, decoded.lyricCenterBasis)
        assertEquals(LyricCenterReference.APP_WINDOW, decoded.lyricCenterReference)
        assertEquals(50f, decoded.lyricCenterOffsetPercent)
        assertEquals(0f, decoded.lyricWordFeatherWidthPercent)
        assertEquals(1_500, decoded.lyricScrollDurationMs)
        assertEquals(0, decoded.lyricStaggerDelayMs)
        assertEquals(8, decoded.lyricBlurDistanceLines)
        // normalized 同样钳制下界与 NaN 回退
        val normalized = ThemeSettings(
            lyricLineOrder = emptyList(),
            lyricCenterOffsetPercent = Float.NaN,
            lyricWordFeatherWidthPercent = 999f,
            lyricScrollDurationMs = 1,
            lyricStaggerDelayMs = 999,
            lyricBlurDistanceLines = 0,
        ).normalized()
        assertEquals(LyricLineKind.entries, normalized.lyricLineOrder)
        assertEquals(0f, normalized.lyricCenterOffsetPercent)
        assertEquals(100f, normalized.lyricWordFeatherWidthPercent)
        assertEquals(100, normalized.lyricScrollDurationMs)
        assertEquals(200, normalized.lyricStaggerDelayMs)
        assertEquals(1, normalized.lyricBlurDistanceLines)
        // 枚举标签与 fromName 回退
        assertEquals("原词", LyricLineKind.ORIGINAL.label)
        assertEquals("翻译", LyricLineKind.TRANSLATION.label)
        assertEquals("罗马音", LyricLineKind.ROMA.label)
        assertEquals("关闭", LyricFuriganaMode.OFF.label)
        assertEquals("上方", LyricFuriganaMode.ABOVE.label)
        assertEquals("下方", LyricFuriganaMode.BELOW.label)
        assertEquals("基于屏幕", LyricCenterBasis.SCREEN.label)
        assertEquals("基于歌词区域", LyricCenterBasis.LYRIC_AREA.label)
        assertEquals("应用窗口中心", LyricCenterReference.APP_WINDOW.label)
        assertEquals("歌词区域中心", LyricCenterReference.LYRIC_AREA.label)
        assertEquals(LyricLineKind.ORIGINAL, LyricLineKind.fromName(null))
        assertEquals(LyricFuriganaMode.ABOVE, LyricFuriganaMode.fromName("ABOVE"))
    }

    @Test
    fun lyricCenterV14_migrationResetsTrappedTripleOnce() {
        // v12 存量偏移 +50% 把当前行钉在屏幕最底下（语义陷阱）：
        // 迁移一次性回正到屏幕正中心
        val migrated = ThemeSettingsCodec.decode(
            "schemaVersion=12\nlyricCenterOffsetPercent=50",
        )
        assertEquals(15, migrated.schemaVersion)
        assertEquals(0f, migrated.lyricCenterOffsetPercent)
        // v13 只清偏移的漏网：参照停在歌词区域中心、基准停在
        // 歌词区域，偏移为 0 落点仍在屏幕中心下方，v14 三项齐清
        val trapped = ThemeSettingsCodec.decode(
            "schemaVersion=13" +
                "\nlyricCenterReference=LYRIC_AREA" +
                "\nlyricCenterBasis=LYRIC_AREA" +
                "\nlyricCenterOffsetPercent=20",
        )
        assertEquals(15, trapped.schemaVersion)
        assertEquals(
            LyricCenterReference.APP_WINDOW,
            trapped.lyricCenterReference,
        )
        assertEquals(LyricCenterBasis.SCREEN, trapped.lyricCenterBasis)
        assertEquals(0f, trapped.lyricCenterOffsetPercent)
        // v14 之后用户再改三项照常生效，不再被清
        val kept = ThemeSettingsCodec.decode(
            "schemaVersion=14" +
                "\nlyricCenterReference=LYRIC_AREA" +
                "\nlyricCenterOffsetPercent=50",
        )
        assertEquals(
            LyricCenterReference.LYRIC_AREA,
            kept.lyricCenterReference,
        )
        assertEquals(50f, kept.lyricCenterOffsetPercent)
    }
}

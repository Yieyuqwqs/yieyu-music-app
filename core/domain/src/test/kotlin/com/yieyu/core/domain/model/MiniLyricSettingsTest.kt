package com.yieyu.core.domain.model

import com.yieyu.core.domain.codec.ThemeSettingsCodec
import org.junit.Assert.assertEquals
import org.junit.Test

class MiniLyricSettingsTest {

    @Test
    fun defaults_matchPreview() {
        val m = MiniLyricSettings()
        assertEquals(20f, m.mainFontSizeSp, 0f)
        assertEquals(17f, m.auxFontSizeSp, 0f)
        assertEquals(6f, m.lineSpacingDp, 0f)
        assertEquals(600, m.scrollDurationMs)
        assertEquals(50, m.staggerDelayMs)
        assertEquals(6f, m.depthBlurMaxDp, 0f)
        assertEquals(4, m.blurDistanceLines)
    }

    @Test
    fun encodeDecode_roundTrip() {
        val m = MiniLyricSettings(
            doubleTapToggleEnabled = false,
            furiganaMode = LyricFuriganaMode.ABOVE,
            textAlign = LyricTextAlign.CENTER,
            mainFontSizeSp = 24f,
            switchAnim = MiniLyricSwitchAnim.SLIDE,
            verticalAlign = MiniLyricVerticalAlign.BOTTOM,
            depthBlurEnabled = false,
        )
        assertEquals(m, MiniLyricSettings.decode(m.encode()))
        assertEquals(MiniLyricSettings(), MiniLyricSettings.decode(null))
        assertEquals(MiniLyricSettings(), MiniLyricSettings.decode("garbage"))
    }

    @Test
    fun normalized_clampsOutOfRange() {
        val m = MiniLyricSettings(
            mainFontSizeSp = 99f, scrollDurationMs = 5, blurDistanceLines = 99,
        ).normalized()
        assertEquals(32f, m.mainFontSizeSp, 0f)
        assertEquals(100, m.scrollDurationMs)
        assertEquals(8, m.blurDistanceLines)
    }

    @Test
    fun themeCodec_roundTripsNewFields() {
        val settings = ThemeSettings(
            lyricTextAlign = LyricTextAlign.RIGHT,
            lyricScrollAlignRule = LyricScrollAlignRule.CENTER,
            lyricLineSpacingDp = 12f,
            lyricCurrentLineHighlightEnabled = true,
            lyricGlobalOffsetMs = -350,
            miniLyric = MiniLyricSettings(mainFontSizeSp = 22f),
            dynamicWallpaperEnabled = false,
            dynamicWallpaperPowerSaveEnabled = false,
            dynamicWallpaperJankDegradeEnabled = false,
        )
        val decoded = ThemeSettingsCodec.decode(
            ThemeSettingsCodec.encode(settings),
        )
        assertEquals(settings.normalized(), decoded)
    }
}

package com.yieyu.feature.player

import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import com.yieyu.core.domain.model.LyricFuriganaMode
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.LyricTextAlign
import com.yieyu.core.domain.model.MiniLyricHeightMode
import com.yieyu.core.domain.model.MiniLyricSettings
import com.yieyu.core.domain.model.MiniLyricSwitchAnim
import com.yieyu.core.domain.model.MiniLyricVerticalAlign
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.util.DuetVoice
import com.yieyu.core.ui.lyricOffsetPositionMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricWindowLogicTest {

    @Test
    fun miniParams_foldIntoSettingsCopy() {
        val settings = ThemeSettings(
            lyricGlobalOffsetMs = 300,
            lyricAnimationEnabled = false,
            miniLyric = MiniLyricSettings(
                doubleTapToggleEnabled = false,
                furiganaMode = LyricFuriganaMode.BELOW,
                backingMarkerEnabled = true,
                textAlign = LyricTextAlign.RIGHT,
                mainFontSizeSp = 24f,
                lineSpacingDp = 12f,
                currentLineHighlightEnabled = false,
                wordFeatherEnabled = false,
                wordFeatherWidthPercent = 80f,
                wordWaveEnabled = true,
                staggerScrollEnabled = false,
                scrollDurationMs = 900,
                staggerDelayMs = 120,
                depthBlurEnabled = false,
                depthBlurMaxDp = 10f,
                blurDistanceLines = 6,
                multiSelectClearEnabled = false,
            ),
        ).miniLyricWindowSettings()
        assertFalse(settings.lyricDoubleTapToggleEnabled)
        assertEquals(LyricFuriganaMode.BELOW, settings.lyricFuriganaMode)
        assertTrue(settings.lyricBackingMarkerEnabled)
        assertEquals(LyricTextAlign.RIGHT, settings.lyricTextAlign)
        assertEquals(24f, settings.lyricFontSizeSp, 0.001f)
        assertEquals(12f, settings.lyricLineSpacingDp, 0.001f)
        assertFalse(settings.lyricCurrentLineHighlightEnabled)
        assertFalse(settings.lyricWordFeatherEnabled)
        assertEquals(80f, settings.lyricWordFeatherWidthPercent, 0.001f)
        assertTrue(settings.lyricWordWaveEnabled)
        assertFalse(settings.lyricStaggerScrollEnabled)
        assertEquals(900, settings.lyricScrollDurationMs)
        assertEquals(120, settings.lyricStaggerDelayMs)
        assertFalse(settings.lyricDepthBlurEnabled)
        assertEquals(10f, settings.lyricDepthBlurMaxDp, 0.001f)
        assertEquals(6, settings.lyricBlurDistanceLines)
        assertFalse(settings.lyricBrowseClearEnabled)
        // 全局偏移共用不被折叠覆盖；迷你动效不受全屏总开关牵连
        assertEquals(300, settings.lyricGlobalOffsetMs)
        assertTrue(settings.lyricAnimationEnabled)
    }

    @Test
    fun sortedLines_andOffsetPosition_alignWithOtherSurfaces() {
        val lines = listOf(
            LyricLine(30_000L, "第三行"),
            LyricLine(10_000L, "第一行"),
            LyricLine(20_000L, "第二行"),
            LyricLine(20_000L, "同刻行"),
        )
        assertEquals(
            listOf("第一行", "第二行", "同刻行", "第三行"),
            lyricWindowSortedLines(lines).map { it.text },
        )
        assertEquals(10_300L, lyricOffsetPositionMs(10_000L, 300))
        assertEquals(9_700L, lyricOffsetPositionMs(10_000L, -300))
        assertEquals(10_000L, lyricOffsetPositionMs(10_000L, 0))
    }

    @Test
    fun onlyCurrent_heightVerticalAndSwitchMotion() {
        val auto = ThemeSettings(
            lyricLineSpacing = 1.5f,
            miniLyric = MiniLyricSettings(
                mainFontSizeSp = 20f,
                auxFontSizeSp = 10f,
                lineSpacingDp = 6f,
                onlyCurrentLine = true,
                heightMode = MiniLyricHeightMode.AUTO,
            ),
        )
        // 主行 20*1.5 + 副行 2*10*1.5 + 行距 6 + 呼吸点槽 18
        assertEquals(84f, lyricWindowHeightDp(auto, 150f, auxLineCount = 2), 0.001f)
        assertEquals(54f, lyricWindowHeightDp(auto, 150f, auxLineCount = 0), 0.001f)
        val manual = auto.copy(
            miniLyric = auto.miniLyric.copy(heightMode = MiniLyricHeightMode.MANUAL),
        )
        assertEquals(150f, lyricWindowHeightDp(manual, 150f, auxLineCount = 2), 0.001f)
        val multiLine = auto.copy(
            miniLyric = auto.miniLyric.copy(onlyCurrentLine = false),
        )
        assertEquals(150f, lyricWindowHeightDp(multiLine, 150f, auxLineCount = 2), 0.001f)
        assertEquals(0.25f, lyricWindowAnchorFraction(MiniLyricVerticalAlign.TOP), 0.001f)
        assertEquals(0.5f, lyricWindowAnchorFraction(MiniLyricVerticalAlign.CENTER), 0.001f)
        assertEquals(0.75f, lyricWindowAnchorFraction(MiniLyricVerticalAlign.BOTTOM), 0.001f)
        assertEquals(
            MiniLyricSwitchMotion(0, 0f, fade = false),
            miniLyricSwitchMotion(MiniLyricSwitchAnim.OFF),
        )
        assertTrue(miniLyricSwitchMotion(MiniLyricSwitchAnim.FADE).fade)
        assertEquals(
            1f,
            miniLyricSwitchMotion(MiniLyricSwitchAnim.SLIDE).slideFraction,
            0.001f,
        )
    }

    @Test
    fun typeScaleExact_andAlignmentFollowsMiniExceptDuetVoices() {
        val settings = ThemeSettings(
            miniLyric = MiniLyricSettings(
                mainFontSizeSp = 26f,
                auxFontSizeSp = 14f,
                textAlign = LyricTextAlign.CENTER,
            ),
        ).miniLyricWindowSettings()
        val typeScale = miniLyricTypeScale(settings)
        assertEquals(26f, typeScale.windowActiveSp, 0.001f)
        assertEquals(14f, typeScale.translationSp, 0.001f)
        assertEquals(14f, typeScale.romaSp, 0.001f)
        assertEquals(TextAlign.Center, lyricWindowTextAlign(settings, DuetVoice.BOTH))
        assertEquals(
            Alignment.CenterHorizontally,
            lyricWindowRowAlignment(settings, DuetVoice.BOTH),
        )
        assertEquals(TextAlign.Start, lyricWindowTextAlign(settings, DuetVoice.FIRST))
        assertEquals(TextAlign.End, lyricWindowTextAlign(settings, DuetVoice.SECOND))
    }
}

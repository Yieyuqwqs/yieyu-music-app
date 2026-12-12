package com.yieyu.core.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.TextMode
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.util.Contrast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * core/ui 的纯逻辑层：时长格式化唯一实现、语言回退、主题令牌派生
 * （强调色对比度修正 / 玻璃反相 / 遮罩下限）、逐字歌词上色进度。
 * Compose 的 Color/AnnotatedString 是纯值类型，可在 JVM 上测。
 */
class UiLogicTest {

    @Test
    fun formatDuration_minutesAndPaddedSeconds() {
        assertEquals("0:00", formatDuration(0L))
        assertEquals("0:05", formatDuration(5_000L))
        assertEquals("1:05", formatDuration(65_000L))
        assertEquals("59:59", formatDuration(3_599_000L))
        // 超过一小时分钟继续累加（播客/有声书），不绕回
        assertEquals("61:01", formatDuration(3_661_000L))
        // 毫秒截断不进位；负数（未知时长占位）钳到 0:00
        assertEquals("0:59", formatDuration(59_999L))
        assertEquals("0:00", formatDuration(-1_000L))
    }

    @Test
    fun appLanguage_unknownFallsBackToChinese() {
        assertEquals(AppLanguage.ZH, AppLanguage.fromName("ZH"))
        assertEquals(AppLanguage.EN, AppLanguage.fromName("EN"))
        assertEquals(AppLanguage.ZH, AppLanguage.fromName(null))
        assertEquals(AppLanguage.ZH, AppLanguage.fromName("fr"))
    }

    @Test
    fun tokens_darkTextGlassInvertsAndAccentReadable() {
        // 用户选了个浅黄强调色 + 深色文字：令牌必须把强调色压到正文可读
        val tokens = ThemeSettings(
            textMode = TextMode.DARK,
            accentArgb = 0xFFFFEB3B.toInt(),
        ).toTokens()
        assertTrue(tokens.darkText)
        assertEquals(Color.White, tokens.glassTint)
        assertEquals(Color.White, tokens.scrimColor)
        assertTrue(
            "强调色在浅底上对比度应达正文 AA",
            Contrast.ratio(tokens.accent.toArgb(), 0xFFFFFFFF.toInt()) >=
                Contrast.AA_NORMAL_TEXT,
        )
        assertFalse(tokens.hasBackgroundImage)
    }

    @Test
    fun tokens_lightTextGlassDarkAndAccentReadable() {
        val tokens = ThemeSettings(
            textMode = TextMode.LIGHT,
            accentArgb = 0xFF1A237E.toInt(),
            backgroundImagePath = "/data/bg.jpg",
        ).toTokens()
        assertFalse(tokens.darkText)
        assertEquals(Color(0xFF10131A), tokens.glassTint)
        assertEquals(Color.Black, tokens.scrimColor)
        assertTrue(
            "强调色在深底上对比度应达正文 AA",
            Contrast.ratio(tokens.accent.toArgb(), 0xFF000000.toInt()) >=
                Contrast.AA_NORMAL_TEXT,
        )
        assertTrue(tokens.hasBackgroundImage)
        // onAccent 必须与修正后的强调色形成可读搭配
        assertTrue(
            Contrast.ratio(tokens.onAccent.toArgb(), tokens.accent.toArgb()) >=
                Contrast.AA_LARGE_TEXT,
        )
    }

    @Test
    fun tokens_playerShowsVideoWallpaperOnlyWithVideoAndSwitchOn() {
        // 根因回归：设视频会清掉背景图路径，播放页判定绝不能只认图片，
        // 否则流体底恒不透明、根布局视频层被整页盖死
        val video = ThemeSettings(
            backgroundImagePath = null,
            backgroundVideoPath = "/data/theme/wallpaper.mp4",
        ).toTokens()
        assertFalse(video.hasBackgroundImage)
        assertTrue(video.hasBackgroundVideo)
        assertTrue(video.playerShowsVideoWallpaper)
        // 用户关掉开关：播放页恢复流体底，不透视频
        assertFalse(
            ThemeSettings(
                backgroundVideoPath = "/data/theme/wallpaper.mp4",
                playerVideoWallpaperEnabled = false,
            ).toTokens().playerShowsVideoWallpaper,
        )
        // 没设视频（只有图片/什么都没设）：不走透视频档
        assertFalse(
            ThemeSettings(backgroundImagePath = "/data/bg.jpg")
                .toTokens().playerShowsVideoWallpaper,
        )
        assertFalse(ThemeSettings().toTokens().playerShowsVideoWallpaper)
    }

    @Test
    fun tokens_scrimAlphaNeverBelowFloorOrRequired() {
        // 用户把遮罩滑杆拉到 0：归一化下限 + 可读性兜底取大者，不能滑没对比度
        val tokens = ThemeSettings(
            textMode = TextMode.LIGHT,
            scrimAlpha = 0f,
            backgroundLuminanceHigh = 1f,
        ).toTokens()
        assertTrue(tokens.scrimAlpha >= ThemeSettings.MIN_SCRIM_ALPHA)
        assertTrue(tokens.scrimAlpha >= tokens.settings.requiredScrimAlpha())
        assertEquals(tokens.settings.glassAlpha, tokens.glassAlpha, 0f)
        assertEquals(tokens.settings.blurRadiusDp.dp, tokens.blurRadius)
    }

    @Test
    fun glassTint_transparentStaysTransparentUnderFallbackBoost() {
        // 底部播放栏透明 tint：无真模糊时 resolvedGlassAlpha 会加重，
        // 合成后仍须全透明，不能被刷成一层黑底
        val boosted = resolvedGlassAlpha(requested = 0f, blurOn = false, blurRadiusDp = 18f)
        assertTrue(boosted > 0f)
        assertEquals(0f, glassTintWithAlpha(Color.Transparent, boosted).alpha, 0f)
        // 不透明 tint 行为不变：请求透明度原样生效
        assertEquals(0.4f, glassTintWithAlpha(Color.White, 0.4f).alpha, 0.001f)
    }

    @Test
    fun wordedText_charsLightUpProgressively() {
        val active = Color.White
        val dim = Color.Black
        val words = listOf(LyricWordUi("你好", startMs = 0L, durationMs = 1_000L))
        // 还没唱到：整词暗色
        val before = wordedText(words, positionMs = 0L, active = active, dim = dim)
        assertEquals("你好", before.text)
        assertTrue(before.spanStyles.all { it.item.color == dim })
        // 唱到一半：第一个字全亮、第二个字还没开始亮
        val middle = wordedText(words, positionMs = 500L, active = active, dim = dim)
        assertEquals(active, middle.spanStyles[0].item.color)
        assertEquals(dim, middle.spanStyles[1].item.color)
        // 唱完：整词亮色
        val after = wordedText(words, positionMs = 1_000L, active = active, dim = dim)
        assertTrue(after.spanStyles.all { it.item.color == active })
    }

    @Test
    fun wordedText_zeroDurationWordUsesNextStart() {
        val words = listOf(
            LyricWordUi("甲", startMs = 0L, durationMs = 0L),
            LyricWordUi("乙", startMs = 1_000L, durationMs = 1_000L),
        )
        // 甲时长未知：按下一字起始推结束，500ms 时甲半亮、乙未亮
        val text = wordedText(words, positionMs = 500L, active = Color.White, dim = Color.Black)
        assertEquals("甲乙", text.text)
        val first = text.spanStyles[0].item.color
        assertTrue(first != Color.White && first != Color.Black)
        assertEquals(Color.Black, text.spanStyles[1].item.color)
    }
}

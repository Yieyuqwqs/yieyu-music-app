package com.yieyu.core.ui

import android.graphics.Typeface
import androidx.compose.ui.text.font.FontFamily
import com.yieyu.core.domain.model.LyricFontFamily
import com.yieyu.core.domain.model.ThemeSettings

/**
 * 歌词字体档位 -> 具体字体对象的唯一映射处。
 *
 * 只用系统自带字体族（不下载字体文件）：沉浸歌词 / 歌词窗走 Compose [FontFamily]，
 * 桌面歌词悬浮窗与歌词海报走平台 [Typeface]，两边共用同一份用户选择，
 * 不会出现「设置里选了衬线、桌面歌词还是默认」。
 */
fun LyricFontFamily.toComposeFontFamily(): FontFamily = when (this) {
    LyricFontFamily.DEFAULT -> FontFamily.Default
    LyricFontFamily.SERIF -> FontFamily.Serif
    LyricFontFamily.MONOSPACE -> FontFamily.Monospace
    LyricFontFamily.CURSIVE -> FontFamily.Cursive
}

fun LyricFontFamily.toTypeface(bold: Boolean = false): Typeface {
    val style = if (bold) Typeface.BOLD else Typeface.NORMAL
    return when (this) {
        LyricFontFamily.DEFAULT -> Typeface.create(Typeface.DEFAULT, style)
        LyricFontFamily.SERIF -> Typeface.create(Typeface.SERIF, style)
        LyricFontFamily.MONOSPACE -> Typeface.create(Typeface.MONOSPACE, style)
        // 系统没有名为 cursive 的字体族时 create 回退默认字体，不崩、不空白
        LyricFontFamily.CURSIVE -> Typeface.create("cursive", style)
    }
}

/**
 * 由基准字号派生各层级字号（sp 数值，调用方 .sp）。
 *
 * 基准 = 沉浸歌词当前行；歌词窗空间小一号（-2），非当前行再小一号，
 * 译文 / 音译按比例缩小。全部钳下限，用户把基准滑到最小时层级仍可读、
 * 不会出现负字号或译文比正文大的倒挂。
 */
data class LyricTypeScale(
    val immersiveSp: Float,
    val windowActiveSp: Float,
    val windowInactiveSp: Float,
    val translationSp: Float,
    val romaSp: Float,
    val lineSpacing: Float,
) {
    fun lineHeightSp(fontSizeSp: Float): Float = fontSizeSp * lineSpacing
}

fun ThemeSettings.lyricTypeScale(): LyricTypeScale {
    val s = normalized()
    val base = s.lyricFontSizeSp
    return LyricTypeScale(
        immersiveSp = base,
        windowActiveSp = (base - 2f).coerceAtLeast(12f),
        windowInactiveSp = (base - 4f).coerceAtLeast(11f),
        translationSp = (base * 0.79f).coerceAtLeast(11f),
        romaSp = (base * 0.68f).coerceAtLeast(10f),
        lineSpacing = s.lyricLineSpacing,
    )
}

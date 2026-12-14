package com.yieyu.core.ui

import com.yieyu.core.domain.model.ThemeSettings

/** 歌词字体解析在 AppFonts.kt（rememberLyricFontFamily / lyricTypeface），
 * 本文件只管字号层级派生。 */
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

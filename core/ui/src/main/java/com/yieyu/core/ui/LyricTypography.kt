package com.yieyu.core.ui

import com.yieyu.core.domain.model.ThemeSettings

/**
 * 歌词字体解析在 AppFonts.kt（rememberLyricFontFamily / lyricTypeface），
 * 本文件只管字号层级派生。
 *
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

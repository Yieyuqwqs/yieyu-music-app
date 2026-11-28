package com.yieyu.core.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** 水墨风配色：淡青天空 + 墨蓝主色 + 朱砂点缀 */
private val InkColors = lightColorScheme(
    primary = Color(0xFF3D5A80),
    onPrimary = Color.White,
    secondary = Color(0xFF7A93B0),
    tertiary = Color(0xFFC0492F),
    background = Color(0xFFF4F8FC),
    onBackground = Color(0xFF20303F),
    surface = Color(0xF2FFFFFF),
    onSurface = Color(0xFF20303F),
    surfaceVariant = Color(0xFFDCE7F2),
    onSurfaceVariant = Color(0xFF5B6E80),
    error = Color(0xFFB3261E),
)

@Composable
fun YieYuTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = InkColors, content = content)
}

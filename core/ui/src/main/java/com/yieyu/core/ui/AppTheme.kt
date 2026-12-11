package com.yieyu.core.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.util.Contrast

/**
 * 全 App 主题入口：只吃用户那一套 [ThemeSettings]。
 *
 * 不跟随系统、没有预设主题可选；深/浅只是用户配置里的文字模式一项。
 * Material 的 colorScheme 与 [YieYuTokens] 从同一份配置派生，
 * 设置页改任何一项，根布局重组即全 App 生效（即时预览）。
 */
@Composable
fun YieYuTheme(
    settings: ThemeSettings = ThemeSettings(),
    content: @Composable () -> Unit,
) {
    val tokens = remember(settings) { settings.toTokens() }
    val colorScheme = remember(tokens) {
        val base = if (tokens.darkText) lightColorScheme() else darkColorScheme()
        // 对话框 / 菜单等 Material 表面要近乎不透明，不能直接用玻璃 alpha
        val surface = Color(
            Contrast.mix(
                tokens.backgroundBase.toArgb(),
                tokens.glassTint.toArgb(),
                0.55f,
            ),
        )
        base.copy(
            primary = tokens.accent,
            onPrimary = tokens.onAccent,
            primaryContainer = tokens.accent.copy(alpha = 0.18f),
            onPrimaryContainer = tokens.onBackground,
            secondary = Color(
                Contrast.mix(
                    tokens.accent.toArgb(),
                    tokens.onBackground.toArgb(),
                    0.35f,
                ),
            ),
            onSecondary = tokens.onAccent,
            tertiary = Color(
                Contrast.ensureContrast(0xFFC0492F.toInt(), tokens.darkText),
            ),
            background = tokens.backgroundBase,
            onBackground = tokens.onBackground,
            surface = surface,
            onSurface = tokens.onBackground,
            surfaceVariant = tokens.glassTint.copy(alpha = 0.35f),
            // 弹窗/菜单是独立窗口采不到背景模糊，表面半透明透出压暗背景，
            // alpha 够高保对比度；真毛玻璃只在主窗口的玻璃面上
            surfaceContainerLowest = surface.copy(alpha = 0.94f),
            surfaceContainerLow = surface.copy(alpha = 0.92f),
            surfaceContainer = surface.copy(alpha = 0.90f),
            surfaceContainerHigh = surface.copy(alpha = 0.88f),
            surfaceContainerHighest = surface.copy(alpha = 0.86f),
            onSurfaceVariant = tokens.onBackgroundVariant,
            outline = tokens.glassBorder,
            outlineVariant = tokens.glassBorder.copy(alpha = 0.5f),
        )
    }
    CompositionLocalProvider(LocalYieYuTokens provides tokens) {
        MaterialTheme(colorScheme = colorScheme, content = content)
    }
}

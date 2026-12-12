package com.yieyu.core.ui

import android.app.Activity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontFamily
import androidx.core.view.WindowCompat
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
    val fontFamily = rememberAppFontFamily(settings)
    val typeface = rememberAppTypeface(settings)
    val typography = remember(fontFamily, tokens.darkText) {
        Typography().withFontFamily(fontFamily, tokens.darkText)
    }
    // 状态栏/导航栏图标随实际文字深浅翻面：浅背景图上白图标看不见就是这么来的。
    // 亮度是导入时采样缓存的，这里只是读结果，零运行时采样开销。
    val view = LocalView.current
    val darkText = tokens.darkText
    SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = darkText
            isAppearanceLightNavigationBars = darkText
        }
    }
    val colorScheme = remember(tokens) {
        val base = if (tokens.darkText) lightColorScheme() else darkColorScheme()
        // 对话框 / 菜单 / sheet 等 Material 表面走玻璃色半透明，
        // 不用不透明白框（真机反馈难看）；独立窗口采不到背景模糊，
        // alpha 保持够高保对比度，透出压暗背景即可
        val surface = tokens.glassTint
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
            surface = surface.copy(alpha = 0.78f),
            onSurface = tokens.onBackground,
            surfaceVariant = tokens.glassTint.copy(alpha = 0.35f),
            // 弹窗/菜单是独立窗口采不到背景模糊，表面半透明透出压暗背景，
            // alpha 够高保对比度；真毛玻璃只在主窗口的玻璃面上
            surfaceContainerLowest = surface.copy(alpha = 0.82f),
            surfaceContainerLow = surface.copy(alpha = 0.78f),
            surfaceContainer = surface.copy(alpha = 0.74f),
            surfaceContainerHigh = surface.copy(alpha = 0.70f),
            surfaceContainerHighest = surface.copy(alpha = 0.66f),
            onSurfaceVariant = tokens.onBackgroundVariant,
            outline = tokens.glassBorder,
            outlineVariant = tokens.glassBorder.copy(alpha = 0.5f),
        )
    }
    CompositionLocalProvider(
        LocalYieYuTokens provides tokens,
        LocalAppTypeface provides typeface,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = typography,
            // 全 App 圆角一处收口：对话框 extraLarge 大圆角、卡片 medium、菜单 large
            shapes = Shapes(
                extraSmall = YieYuShapes.small,
                small = YieYuShapes.small,
                medium = YieYuShapes.card,
                large = YieYuShapes.large,
                extraLarge = YieYuShapes.dialog,
            ),
            content = content,
        )
    }
}

/** 全字阶统一换字体：全局字体一处生效，不逐页传 fontFamily */
private fun Typography.withFontFamily(family: FontFamily, darkText: Boolean): Typography {
    // 静态保底：极轻的反相文字阴影，背景图局部明暗交界处字不糊；
    // 零运行时计算，高亮态另有衬底保证被点中的项绝对清晰
    val shadow = Shadow(
        color = if (darkText) Color.White.copy(alpha = 0.35f)
        else Color.Black.copy(alpha = 0.45f),
        offset = Offset(0f, 1f),
        blurRadius = 2f,
    )
    // 书法/楷体等装饰字体字形常超出 em 框（长撇捺、上下出头），
    // Material 默认行高（约 1.33×字号）+ Compose 默认 includeFontPadding=false
    // 会把单行小字的上下沿裁掉（真机：歌名下歌手·专辑小字被截一半）。
    // 结构解在字阶层统一做，不逐页打补丁：
    // - includeFontPadding=true：按字体实际 ascent/descent 留边；
    // - lineHeight 下限 1.5×字号（已有更大行高保持不变）；
    // - LineHeightStyle Trim.None：首尾行不裁行高盒。
    fun TextStyle.withFamily(): TextStyle {
        val minLineHeight = (fontSize.value * 1.5f).sp
        return copy(
            fontFamily = family,
            shadow = shadow,
            lineHeight = if (lineHeight.value < minLineHeight.value) {
                minLineHeight
            } else {
                lineHeight
            },
            platformStyle = PlatformTextStyle(includeFontPadding = true),
            lineHeightStyle = LineHeightStyle(
                alignment = LineHeightStyle.Alignment.Center,
                trim = LineHeightStyle.Trim.None,
            ),
        )
    }
    return Typography(
        displayLarge = displayLarge.withFamily(),
        displayMedium = displayMedium.withFamily(),
        displaySmall = displaySmall.withFamily(),
        headlineLarge = headlineLarge.withFamily(),
        headlineMedium = headlineMedium.withFamily(),
        headlineSmall = headlineSmall.withFamily(),
        titleLarge = titleLarge.withFamily(),
        titleMedium = titleMedium.withFamily(),
        titleSmall = titleSmall.withFamily(),
        bodyLarge = bodyLarge.withFamily(),
        bodyMedium = bodyMedium.withFamily(),
        bodySmall = bodySmall.withFamily(),
        labelLarge = labelLarge.withFamily(),
        labelMedium = labelMedium.withFamily(),
        labelSmall = labelSmall.withFamily(),
    )
}

package com.yieyu.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * 玻璃卡片：半透明底 + 细描边 + 顶部高光。
 *
 * 默认值全部走主题令牌——底色与文字反相、透明度是用户在设置里调的那个值，
 * 所以换背景图后所有卡片自动跟随，不用逐页改。
 * 调用方仍可传 tint/alpha 覆盖（如 MiniPlayer 用封面色时自己保证对比度）。
 */
@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = YieYuShapes.large,
    tint: Color? = null,
    alpha: Float? = null,
    borderAlpha: Float? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    val resolvedTint = tint ?: tokens.glassTint
    val resolvedAlpha = alpha ?: tokens.glassAlpha
    val resolvedBorder = tokens.glassBorder.copy(
        alpha = borderAlpha ?: tokens.glassBorder.alpha,
    )
    Box(
        modifier = modifier
            .clip(shape)
            .background(resolvedTint.copy(alpha = resolvedAlpha))
            .border(1.dp, resolvedBorder, shape)
            .background(
                brush = Brush.verticalGradient(
                    listOf(
                        tokens.onBackground.copy(alpha = 0.10f),
                        Color.Transparent,
                    ),
                ),
                shape = RectangleShape,
            ),
        content = content,
    )
}

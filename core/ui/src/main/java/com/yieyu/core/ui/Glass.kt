package com.yieyu.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.matchParentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * 玻璃面：真毛玻璃（背景模糊采样）+ 半透明色底 + 细描边 + 顶部高光。
 *
 * 背景模糊走 [glassBackdrop]：采样全 App 背景层（背景图/水墨/播放页流体）
 * 并在卡片区域内模糊，玻璃透明度与模糊半径都是用户在外观设置里调的值。
 * API < 31 / 半径关掉 / 没有登记背景层时降级为半透明底并自动加重底色，
 * 文字对比度不回退（见 [resolvedGlassAlpha]）。
 *
 * @param backdrop 是否采样背景模糊。弹窗/底部菜单是独立窗口，
 *   窗口坐标与背景层对不齐，必须传 false 走加重底色路径。
 * 调用方仍可传 tint/alpha 覆盖（如 MiniPlayer 用封面色时自己保证对比度）。
 */
@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = YieYuShapes.large,
    tint: Color? = null,
    alpha: Float? = null,
    borderAlpha: Float? = null,
    backdrop: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    val resolvedTint = tint ?: tokens.glassTint
    val blurOn = backdrop && glassBlurAvailable()
    val resolvedAlpha = resolvedGlassAlpha(
        requested = alpha ?: tokens.glassAlpha,
        blurOn = blurOn,
        // 独立窗口传 backdrop=false 时按「想要模糊但拿不到」加重底色；
        // 用户把半径调到 0 是主动关，尊重其透明度原值
        blurRadiusDp = if (backdrop) tokens.glassBlurRadius.value else 1f,
    )
    val resolvedBorder = tokens.glassBorder.copy(
        alpha = borderAlpha ?: tokens.glassBorder.alpha,
    )
    Box(modifier = modifier.clip(shape)) {
        if (blurOn) {
            // 模糊采样层：只占玻璃面本身，成本与面积成正比
            Box(Modifier.matchParentSize().glassBackdrop(shape))
        }
        Box(
            Modifier
                .matchParentSize()
                .background(glassTintWithAlpha(resolvedTint, resolvedAlpha)),
        )
        Box(
            Modifier
                .matchParentSize()
                .background(
                    brush = Brush.verticalGradient(
                        listOf(
                            tokens.onBackground.copy(alpha = 0.10f),
                            Color.Transparent,
                        ),
                    ),
                    shape = RectangleShape,
                )
                .border(1.dp, resolvedBorder, shape),
        )
        content()
    }
}

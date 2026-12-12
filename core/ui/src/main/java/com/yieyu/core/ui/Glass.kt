package com.yieyu.core.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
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
 * @param highlightAlpha 顶部高光强度；透明面（如底部播放栏）传 0，
 *   免得高光渐变在透明底上又刷出一层颜色。
 * 调用方仍可传 tint/alpha 覆盖（如 MiniPlayer 传透明 tint 只留模糊与描边）。
 *
 * 结构口径：模糊采样 + 色底 + 高光渐变 + 描边全部挂在外层 Box 的
 * Modifier 链上（drawBehind 顺序即叠放顺序），不再为每层各建一个
 * matchParentSize 子 Box——旧结构每张玻璃面多 3 个布局节点，
 * MiniPlayer/评论层/播放页每帧布局绘制都白付一轮。
 */
@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = YieYuShapes.large,
    tint: Color? = null,
    alpha: Float? = null,
    borderAlpha: Float? = null,
    backdrop: Boolean = true,
    highlightAlpha: Float = 0.10f,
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
    val tintColor = glassTintWithAlpha(resolvedTint, resolvedAlpha)
    // 高光渐变按颜色 remember，不在每次重组时新建 Brush + 颜色列表
    val highlightBrush = remember(tokens.onBackground, highlightAlpha) {
        Brush.verticalGradient(
            listOf(
                tokens.onBackground.copy(alpha = highlightAlpha),
                Color.Transparent,
            ),
        )
    }
    Box(
        modifier = modifier
            .clip(shape)
            // 模糊采样层：只占玻璃面本身，成本与面积成正比；
            // 挂在外层链上与旧 matchParentSize 子 Box 同 bounds
            // （调用方 padding 在链首，采样区不含 padding，与旧一致）
            .then(if (blurOn) Modifier.glassBackdrop(shape) else Modifier)
            .drawBehind {
                drawRect(tintColor)
                drawRect(highlightBrush)
                // 描边与 Modifier.border 同口径：整条线收在 bounds 内
                val strokePx = 1.dp.toPx()
                val inset = strokePx / 2f
                withTransform({ translate(inset, inset) }) {
                    drawOutline(
                        outline = shape.createOutline(
                            Size(
                                (size.width - strokePx).coerceAtLeast(0f),
                                (size.height - strokePx).coerceAtLeast(0f),
                            ),
                            layoutDirection,
                            this,
                        ),
                        color = resolvedBorder,
                        style = Stroke(strokePx),
                    )
                }
            },
    ) {
        content()
    }
}

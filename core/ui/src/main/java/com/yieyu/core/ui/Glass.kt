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

/** 玻璃面：真毛玻璃（背景模糊采样）+ 半透明色底 + 细描边 + 顶部高光。 */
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
        blurRadiusDp = listOf(1f, tokens.glassBlurRadius.value)[backdrop.compareTo(false)],
    )
    val resolvedBorder = tokens.glassBorder.copy(
        alpha = borderAlpha ?: tokens.glassBorder.alpha,
    )
    val tintColor = glassTintWithAlpha(resolvedTint, resolvedAlpha)
    // 高光渐变按颜色 remember，不在每次重组时新建 Brush + 颜色列表
    val highlightBrush = remember(tokens.onBackground) {
        Brush.verticalGradient(
            listOf(
                tokens.onBackground.copy(alpha = 0.10f),
                Color.Transparent,
            ),
        )
    }
    Box(
        modifier = modifier
            .clip(shape)
            // 模糊采样层：只占玻璃面本身，成本与面积成正比；挂在外层链上与旧 matchParentSize 子 Box
            // 同 bounds （调用方 padding 在链首，采样区不含 padding，与旧一致）
            .thenWhen(blurOn) { Modifier.glassBackdrop(shape) }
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

/** 条件 Modifier 骨架：条件成立才拼上附加链，否则原样。
 * 附加链本身可能是 @Composable（如 glassBackdrop），故骨架与 lambda 都标 @Composable；
 * 条件不成立时不调用 lambda，与旧 if 分支同口径（hook 不白跑）。 */
@Composable
internal fun Modifier.thenWhen(
    condition: Boolean,
    modifier: @Composable () -> Modifier,
): Modifier = condition.takeIf { it }?.let { then(modifier()) } ?: this

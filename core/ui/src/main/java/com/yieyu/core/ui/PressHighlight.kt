package com.yieyu.core.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.dp

/**
 * 交互高亮：点到/聚焦到哪个元素，哪个元素的字就绝对清晰。
 *
 * 背景图再花哨，静态文字也只能靠遮罩兜底；但用户正盯着看的那一项
 * （按下中 / 键盘遥控器聚焦中）可以给足衬底：足够不透明的玻璃色底
 * （与文字反相）+ 强调色描边，松开/失焦平滑退回透明。
 * 全 App 一处实现：设置条目、列表行、歌词行、按钮都走这里，
 * 不逐页写按下态。零背景采样、零逐帧计算——只读 interaction 状态。
 */

/** 高亮是否激活（按下或聚焦或悬停），给文字提至全不透明/对比色用（不加粗） */
@Composable
fun MutableInteractionSource.collectHighlightActiveAsState(): Boolean {
    val pressed by collectIsPressedAsState()
    val focused by collectIsFocusedAsState()
    val hovered by collectIsHoveredAsState()
    return pressed || focused || hovered
}

/**
 * 高亮衬底 Modifier：与已有 clickable 共用同一个 [interactionSource] 时用它，
 * 例如卡片行自己管理 combinedClickable 的场合。
 */
@Composable
fun Modifier.pressHighlight(
    interactionSource: MutableInteractionSource,
    shape: Shape = YieYuShapes.medium,
    // 歌词行等内容需要模糊溢出时传 false：只画圆角衬底，不裁内容
    clip: Boolean = true,
): Modifier {
    val tokens = LocalYieYuTokens.current
    val active = interactionSource.collectHighlightActiveAsState()
    // 三条同规格 tween（底 alpha / 描边 alpha / 缩放）合成一条进度：
    // 旧实现三份 animateFloatAsState 且 alpha 在组合阶段读，
    // 按下/松开的每一帧都重组整行（列表行、设置条目全中招）。
    // 现在只留一条进度 State，读数全部推迟到 layer/draw 阶段，
    // 动画帧只重绘这一行、不重组；视觉数值与旧实现逐项等价
    // （同 tween 线性比例：alpha=0.62p、描边=0.85p、scale=1+0.015p）。
    val progress = animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = tween(durationMillis = if (active) 90 else 220),
        label = "pressHighlight",
    )
    val tint = tokens.glassTint
    val accent = tokens.accent
    return this
        .graphicsLayer {
            val scale = 1f + HIGHLIGHT_SCALE_DELTA * progress.value
            scaleX = scale
            scaleY = scale
        }
        .then(if (clip) Modifier.clip(shape) else Modifier)
        .drawBehind {
            val p = progress.value
            if (p <= 0f) return@drawBehind
            drawOutline(
                outline = shape.createOutline(size, layoutDirection, this),
                color = tint.copy(alpha = HIGHLIGHT_ALPHA * p),
            )
            // 描边与 Modifier.border 同口径：整条线收在 bounds 内
            // （轮廓按半线宽内缩再描），不被 clip 裁掉一半
            val strokePx = HIGHLIGHT_BORDER_WIDTH.toPx()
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
                    color = accent.copy(alpha = HIGHLIGHT_BORDER_ALPHA * p),
                    style = Stroke(strokePx),
                )
            }
        }
}

/** 可点 + 高亮一步到位（替代裸 clickable + 默认涟漪） */
@Composable
fun Modifier.highlightClickable(
    shape: Shape = YieYuShapes.medium,
    enabled: Boolean = true,
    clip: Boolean = true,
    onClick: () -> Unit,
): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    return this
        .pressHighlight(interactionSource, shape, clip)
        .clickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            onClick = onClick,
        )
}

/** 长按版：歌曲行等 combinedClickable 场合 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.highlightCombinedClickable(
    shape: Shape = YieYuShapes.medium,
    enabled: Boolean = true,
    clip: Boolean = true,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    onDoubleClick: (() -> Unit)? = null,
): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    return this
        .pressHighlight(interactionSource, shape, clip)
        .combinedClickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            onClick = onClick,
            onLongClick = onLongClick,
            onDoubleClick = onDoubleClick,
        )
}

/**
 * 歌词行点按策略：单击 seek、双击切播放/暂停，两者独立可空。
 * 双击回调为空（设置关掉或调用方没传）时不挂双击手势，
 * 单击不被双击判定窗口拖慢；两者都空则整行不可点。
 */
@Composable
fun Modifier.lyricTap(
    onSeek: (() -> Unit)?,
    onDoubleTapToggle: (() -> Unit)?,
    shape: Shape = YieYuShapes.medium,
): Modifier = when {
    onSeek == null && onDoubleTapToggle == null -> this
    else -> highlightCombinedClickable(
        shape = shape,
        clip = false,
        onClick = { onSeek?.invoke() },
        onDoubleClick = onDoubleTapToggle,
    )
}

/**
 * 当前行背景高亮：强调色半透明衬底 + 细描边，换行时淡入淡出。
 * [enabled] 关掉（设置关或浏览清晰中）时只剩文字本身的高亮色，
 * 衬底完全不画；进度只在 draw 阶段读，不重组行内容。
 */
@Composable
fun Modifier.lyricCurrentLineBackground(
    isActive: Boolean,
    enabled: Boolean,
    shape: Shape = YieYuShapes.medium,
): Modifier {
    val tokens = LocalYieYuTokens.current
    val progress = animateFloatAsState(
        targetValue = when {
            isActive && enabled -> 1f
            else -> 0f
        },
        animationSpec = tween(durationMillis = 260),
        label = "lyric-current-background",
    )
    val accent = tokens.accent
    return this.drawBehind {
        val p = progress.value
        when {
            p <= 0f -> Unit
            else -> {
                drawOutline(
                    outline = shape.createOutline(size, layoutDirection, this),
                    color = accent.copy(alpha = CURRENT_LINE_BACKGROUND_ALPHA * p),
                )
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
                        color = accent.copy(alpha = CURRENT_LINE_BORDER_ALPHA * p),
                        style = Stroke(strokePx),
                    )
                }
            }
        }
    }
}

/**
 * 高亮容器：内容能拿到激活态，文字据此全不透明/换对比色（字重不变）——
 * 设置条目这类「字本身也要变清晰」的行用它。
 */
@Composable
fun HighlightContainer(
    modifier: Modifier = Modifier,
    shape: Shape = YieYuShapes.medium,
    enabled: Boolean = true,
    onClick: () -> Unit,
    content: @Composable (active: Boolean) -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val active = interactionSource.collectHighlightActiveAsState()
    Box(
        modifier = modifier
            .pressHighlight(interactionSource, shape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            ),
    ) {
        content(active)
    }
}

/**
 * 高亮底不透明度：玻璃色与文字反相，0.62 叠在任意背景图上
 * 都能把文字对比度拉到 4.5:1 以上（深字压白底/浅字压深底同理），
 * 又不至于变成一块死白/死黑贴纸。
 */
private const val HIGHLIGHT_ALPHA = 0.62f

/** 高亮描边不透明度（满进度时） */
private const val HIGHLIGHT_BORDER_ALPHA = 0.85f

/** 高亮描边宽 */
private val HIGHLIGHT_BORDER_WIDTH = 1.5.dp

/** 高亮缩放增量（满进度 scale = 1.015） */
private const val HIGHLIGHT_SCALE_DELTA = 0.015f

/** 当前行背景衬底不透明度：够醒目又不压字 */
private const val CURRENT_LINE_BACKGROUND_ALPHA = 0.16f

/** 当前行背景描边不透明度 */
private const val CURRENT_LINE_BORDER_ALPHA = 0.38f

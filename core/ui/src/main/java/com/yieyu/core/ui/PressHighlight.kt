package com.yieyu.core.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Shape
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
    val alpha by animateFloatAsState(
        targetValue = if (active) HIGHLIGHT_ALPHA else 0f,
        animationSpec = tween(durationMillis = if (active) 90 else 220),
        label = "pressHighlightAlpha",
    )
    val borderAlpha by animateFloatAsState(
        targetValue = if (active) 0.85f else 0f,
        animationSpec = tween(durationMillis = if (active) 90 else 220),
        label = "pressHighlightBorder",
    )
    val scale by animateFloatAsState(
        targetValue = if (active) 1.015f else 1f,
        animationSpec = tween(durationMillis = if (active) 90 else 220),
        label = "pressHighlightScale",
    )
    return this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .then(if (clip) Modifier.clip(shape) else Modifier)
        .background(tokens.glassTint.copy(alpha = alpha), shape)
        .border(1.5.dp, tokens.accent.copy(alpha = borderAlpha), shape)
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
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    return this
        .pressHighlight(interactionSource, shape)
        .combinedClickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            onClick = onClick,
            onLongClick = onLongClick,
        )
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

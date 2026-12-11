package com.yieyu.core.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import coil.compose.SubcomposeAsyncImage
import coil.compose.SubcomposeAsyncImageContent

/**
 * 统一封面组件：加载中 / 失败 / 无图都有占位，不再是透明空洞。
 *
 * 占位是强调色渐变 + 手绘音符（不引图标库进 core/ui），
 * 颜色走令牌，换主题自动跟随。
 */
@Composable
fun CoverImage(
    model: Any?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    shape: Shape = YieYuShapes.small,
    contentScale: ContentScale = ContentScale.Crop,
) {
    val tokens = LocalYieYuTokens.current
    Box(modifier = modifier.clip(shape).background(tokens.glassTint.copy(alpha = 0.35f))) {
        if (model == null || (model is String && model.isBlank())) {
            CoverPlaceholder()
        } else {
            SubcomposeAsyncImage(
                model = model,
                contentDescription = contentDescription,
                contentScale = contentScale,
                modifier = Modifier.fillMaxSize(),
                loading = { CoverPlaceholder() },
                error = { CoverPlaceholder() },
                success = {
                    // 加载完成淡入而不是硬切：占位 -> 封面的跳变在列表滚动时很扎眼
                    var shown by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) { shown = true }
                    val alpha by animateFloatAsState(
                        targetValue = if (shown) 1f else 0f,
                        animationSpec = tween(280),
                        label = "cover-fade",
                    )
                    SubcomposeAsyncImageContent(
                        modifier = Modifier.graphicsLayer { this.alpha = alpha },
                    )
                },
            )
        }
    }
}

@Composable
private fun CoverPlaceholder() {
    val tokens = LocalYieYuTokens.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.linearGradient(
                    listOf(
                        tokens.accent.copy(alpha = 0.55f),
                        tokens.backgroundBase,
                    ),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        val note = tokens.onBackground.copy(alpha = 0.75f)
        Canvas(Modifier.fillMaxSize(0.55f)) {
            val w = size.width
            val h = size.height
            val stemX = w * 0.62f
            val stemTop = h * 0.16f
            val headCenter = Offset(w * 0.42f, h * 0.78f)
            val headRadius = w * 0.20f
            // 符干
            drawLine(
                color = note,
                start = Offset(stemX, stemTop),
                end = Offset(stemX, headCenter.y),
                strokeWidth = w * 0.07f,
                cap = StrokeCap.Round,
            )
            // 符尾
            drawLine(
                color = note,
                start = Offset(stemX, stemTop),
                end = Offset(w * 0.86f, h * 0.34f),
                strokeWidth = w * 0.07f,
                cap = StrokeCap.Round,
            )
            // 符头
            drawOval(
                color = note,
                topLeft = Offset(headCenter.x - headRadius, headCenter.y - headRadius * 0.75f),
                size = androidx.compose.ui.geometry.Size(headRadius * 2f, headRadius * 1.5f),
            )
        }
    }
}

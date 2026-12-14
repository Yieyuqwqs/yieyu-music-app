package com.yieyu.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImage
import coil.request.ImageRequest

/** 统一封面组件：加载中 / 失败 / 无图都有占位，不再是透明空洞。占位是强调色渐变 + 手绘音符（不引图标库
 * 进 core/ui），颜色走令牌，换主题自动跟随。 */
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
        val placeholder = rememberCoverPlaceholderPainter()
        if (model == null || (model is String && model.isBlank())) {
            Box(Modifier.fillMaxSize().background(placeholderBrush(tokens)))
            CoverNote()
        } else {
            val context = LocalContext.current
            // request 按 model remember：重组不重建、不重发请求；
            // 调用方已传 ImageRequest（如定尺寸 320）时只叠 crossfade，不动它的尺寸/缓存口径
            val request = remember(model, context) {
                when (model) {
                    is ImageRequest -> model.newBuilder().crossfade(COVER_CROSSFADE_MS).build()
                    else -> ImageRequest.Builder(context)
                        .data(model)
                        .crossfade(COVER_CROSSFADE_MS)
                        .build()
                }
            }
            AsyncImage(
                model = request,
                contentDescription = contentDescription,
                contentScale = contentScale,
                placeholder = placeholder,
                error = placeholder,
                fallback = placeholder,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

private const val COVER_CROSSFADE_MS = 280

private fun placeholderBrush(tokens: YieYuTokens): Brush = Brush.linearGradient(
    listOf(
        tokens.accent.copy(alpha = 0.55f),
        tokens.backgroundBase,
    ),
)

/** 占位 Painter：渐变底 + 居中音符，全部在绘制阶段，无组合节点 */
@Composable
private fun rememberCoverPlaceholderPainter(): Painter {
    val tokens = LocalYieYuTokens.current
    return remember(tokens.accent, tokens.backgroundBase, tokens.onBackground) {
        CoverPlaceholderPainter(
            brush = placeholderBrush(tokens),
            noteColor = tokens.onBackground.copy(alpha = 0.75f),
        )
    }
}

private class CoverPlaceholderPainter(
    private val brush: Brush,
    private val noteColor: Color,
) : Painter() {
    override val intrinsicSize: Size = Size.Unspecified

    override fun DrawScope.onDraw() {
        drawRect(brush)
        drawCoverNote(noteColor)
    }
}

/** 无图时的音符（与占位 Painter 同一画法，走 Canvas 一次） */
@Composable
private fun CoverNote() {
    val tokens = LocalYieYuTokens.current
    val note = tokens.onBackground.copy(alpha = 0.75f)
    androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
        drawCoverNote(note)
    }
}

/** 音符画法唯一出处：占位区中央 55% 见方的音符（符干 + 符尾 + 符头），Painter 与 Canvas 共用，
 * 不各画一套。 */
private fun DrawScope.drawCoverNote(note: Color) {
    val w = size.width * 0.55f
    val h = size.height * 0.55f
    val left = (size.width - w) / 2f
    val top = (size.height - h) / 2f
    val stemX = left + w * 0.62f
    val stemTop = top + h * 0.16f
    val headCenter = Offset(left + w * 0.42f, top + h * 0.78f)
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
        end = Offset(left + w * 0.86f, top + h * 0.34f),
        strokeWidth = w * 0.07f,
        cap = StrokeCap.Round,
    )
    // 符头
    drawOval(
        color = note,
        topLeft = Offset(headCenter.x - headRadius, headCenter.y - headRadius * 0.75f),
        size = Size(headRadius * 2f, headRadius * 1.5f),
    )
}

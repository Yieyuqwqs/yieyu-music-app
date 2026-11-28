package com.yieyu.core.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * 流体玻璃卡片：半透明 + 细描边 + 顶部高光。
 * API 31+ 的模糊由调用方通过 Modifier.blur 传入背景做，避免 24~30 无效果。
 */
@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(22.dp),
    tint: Color = Color.White,
    alpha: Float = 0.22f,
    borderAlpha: Float = 0.35f,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .clip(shape)
            .background(tint.copy(alpha = alpha))
            .border(1.dp, Color.White.copy(alpha = borderAlpha), shape)
            .background(
                brush = Brush.verticalGradient(
                    listOf(Color.White.copy(alpha = 0.18f), Color.Transparent),
                ),
                shape = RectangleShape,
            ),
        content = content,
    )
}

/** 是否支持真实模糊（RenderEffect） */
val supportsBlur: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

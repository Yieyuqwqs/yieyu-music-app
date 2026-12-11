package com.yieyu.core.ui

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.yieyu.core.domain.model.ThemeSettings
import java.io.File
import kotlin.math.abs

/**
 * 全 App 背景：根布局铺一层，所有 Tab / 播放页 / MiniPlayer 区域共用。
 *
 * - 用户设了背景图：图片铺满（可模糊）+ 遮罩压暗/压亮（有下限，保文字对比度）；
 * - 没设图：强调色渐变底 + 水墨远山飘雪（颜色随深浅文字模式走）。
 *
 * 模糊走 Modifier.blur（API 31+ 真模糊）；24~30 无此能力，
 * 自动加重遮罩补偿，不假装有模糊。
 *
 * 同时把背景层登记为真毛玻璃的采样源（[captureGlassBackdrop]）：
 * 卡片/底栏/MiniPlayer 在自己区域内采样这层并模糊，见 BackdropGlass.kt。
 * 只录背景本身，前景内容是兄弟节点不进采样层。
 */
@Composable
fun AppBackground(
    settings: ThemeSettings = ThemeSettings(),
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val tokens = LocalYieYuTokens.current
    val imagePath = settings.backgroundImagePath?.takeIf { File(it).isFile }
    val backdropState = rememberGlassBackdropState()
    // 背景图异步加载完成要重录采样层，否则玻璃一直采到加载前的底色
    var imageVersion by remember { mutableIntStateOf(0) }

    Box(modifier = modifier.fillMaxSize().background(tokens.backgroundBase)) {
        Box(
            Modifier
                .fillMaxSize()
                .captureGlassBackdrop(
                    state = backdropState,
                    key = settings to imageVersion,
                ),
        ) {
            if (imagePath != null) {
                val blurSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                AsyncImage(
                    model = File(imagePath),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    onSuccess = { imageVersion++ },
                    modifier = Modifier
                        .fillMaxSize()
                        .then(
                            if (blurSupported && tokens.blurRadius > 0.dp) {
                                Modifier.blur(tokens.blurRadius)
                            } else {
                                Modifier
                            },
                        ),
                )
                // 遮罩：下限已在 ThemeSettings.normalized 里钳住；
                // 低版本没模糊时再多压一层，文字才不跟图片细节打架
                val scrim = if (blurSupported) {
                    tokens.scrimAlpha
                } else {
                    (tokens.scrimAlpha + 0.15f).coerceAtMost(ThemeSettings.MAX_SCRIM_ALPHA)
                }
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(tokens.scrimColor.copy(alpha = scrim)),
                )
            } else {
                InkScene(tokens)
            }
        }
        CompositionLocalProvider(LocalGlassBackdrop provides backdropState) {
            content()
        }
    }
}

/** 无背景图时的绘制底：渐变 + 三层远山 + 飘雪，色调跟随用户配置 */
@Composable
private fun InkScene(tokens: YieYuTokens) {
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val base = tokens.backgroundBase
        val accent = tokens.accent

        drawRect(
            brush = Brush.verticalGradient(
                0f to base,
                0.55f to accent.copy(alpha = if (tokens.darkText) 0.16f else 0.28f),
                1f to base,
            ),
        )

        // 三层远山，越远越淡
        mountainLayer(w, h, 0.46f, 0.13f, accent.copy(alpha = 0.18f), seed = 7)
        mountainLayer(w, h, 0.58f, 0.18f, accent.copy(alpha = 0.24f), seed = 21)
        mountainLayer(w, h, 0.72f, 0.22f, accent.copy(alpha = 0.32f), seed = 43)

        // 飘雪：确定性伪随机，避免每帧乱跳；深色文字模式下雪是深色微粒
        val flake = tokens.onBackground.copy(alpha = 0.5f)
        var rnd = 12_345
        repeat(140) {
            rnd = rnd * 1_103_515_245 + 12_345
            val x = abs(rnd % 1000) / 1000f * w
            rnd = rnd * 1_103_515_245 + 12_345
            val y = abs(rnd % 1000) / 1000f * h * 0.9f
            rnd = rnd * 1_103_515_245 + 12_345
            val r = (abs(rnd % 100) / 100f) * 2.4.dp.toPx() + 0.6.dp.toPx()
            drawCircle(color = flake, radius = r, center = Offset(x, y))
        }

        // 底部柔光，给迷你播放条压一点层次（colorStops 是 0..1 分数）
        drawRect(
            brush = Brush.verticalGradient(
                0.72f to Color.Transparent,
                1f to tokens.scrimColor.copy(alpha = 0.12f),
            ),
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.mountainLayer(
    w: Float,
    h: Float,
    baseRatio: Float,
    heightRatio: Float,
    color: Color,
    seed: Int,
) {
    val baseY = h * baseRatio
    val amp = h * heightRatio
    val path = androidx.compose.ui.graphics.Path().apply {
        moveTo(0f, baseY)
        var x = 0f
        var rnd = seed
        while (x < w) {
            val step = w / 5.5f
            rnd = rnd * 1_103_515_245 + 12_345
            val peak = baseY - amp * (0.35f + abs(rnd % 100) / 160f)
            quadraticTo(x + step / 2f, peak, x + step, baseY - amp * 0.12f)
            x += step
        }
        lineTo(w, h)
        lineTo(0f, h)
        close()
    }
    drawPath(path = path, color = color)
}

package com.yieyu.core.ui

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** 真毛玻璃（backdrop blur）自研实现，不引 Haze：选型理由：
 * 当前 Compose BOM 2024.10.01（UI 1.7.5）。 */
class GlassBackdropState internal constructor(
    internal val layer: GraphicsLayer,
) {
    /** 背景层左上角在窗口中的坐标（px）；玻璃面靠它对齐采样。 */
    internal var positionInWindow: Offset = Offset.Zero

    /** 上次录制时的 key/尺寸：没变就不重录全屏层 */
    internal var recordedKey: Any? = null
    internal var recordedSize: IntSize = IntSize.Zero
}

/** 当前可采样的背景层；null = 没有登记背景（预览/独立窗口），玻璃面降级 */
val LocalGlassBackdrop = staticCompositionLocalOf<GlassBackdropState?> { null }

@Composable
fun rememberGlassBackdropState(): GlassBackdropState {
    val layer = rememberGraphicsLayer()
    return remember(layer) { GlassBackdropState(layer) }
}

/** 真模糊可用条件：API 31+ 且用户没把玻璃模糊半径关掉 */
@Composable
fun glassBlurAvailable(): Boolean {
    val tokens = LocalYieYuTokens.current
    return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        tokens.glassBlurRadius > 0.dp &&
        LocalGlassBackdrop.current != null
}

/** 把一个背景层登记为玻璃采样源。挂在背景容器上（只挂背景本身，不要挂包含前景内容的容器，
 * 否则玻璃会把自己也录进去）。 */
fun Modifier.captureGlassBackdrop(
    state: GlassBackdropState,
    key: Any?,
    underlay: GlassBackdropState? = null,
): Modifier = this
    .onGloballyPositioned { state.positionInWindow = it.positionInWindow() }
    .drawWithContent {
        val layerSize = IntSize(
            size.width.roundToInt().coerceAtLeast(1),
            size.height.roundToInt().coerceAtLeast(1),
        )
        (state.recordedKey != key || state.recordedSize != layerSize)
            .takeIf { it }?.let {
            state.recordedKey = key
            state.recordedSize = layerSize
            state.layer.record(layerSize) {
                underlay?.takeIf { it.layer.size != IntSize.Zero }?.let { source ->
                    val dx = source.positionInWindow.x - state.positionInWindow.x
                    val dy = source.positionInWindow.y - state.positionInWindow.y
                    withTransform({ translate(dx, dy) }) { drawLayer(source.layer) }
                }
                this@drawWithContent.drawContent()
            }
        }
        drawLayer(state.layer)
    }

/** 玻璃面背景：在本元素区域内画模糊后的背景层。只画模糊采样，玻璃色底/描边/高光由调用方叠（见
 * GlassSurface）。不可用（低版本/半径 0/无背景层）时什么都不画，调用方加重底色兜底。 */
@Composable
fun Modifier.glassBackdrop(shape: Shape = RectangleShape): Modifier {
    val tokens = LocalYieYuTokens.current
    val backdrop = LocalGlassBackdrop.current
    val radiusDp = tokens.glassBlurRadius
    // 半径量化到 1dp 档：滑杆拖动时 RenderEffect 只按档重建，不逐 tick 新建。
    // remember 必须无条件调用（半径滑到 0 / 背景层出现消失时 hook 数不能变）
    val radiusPx = with(androidx.compose.ui.platform.LocalDensity.current) {
        radiusDp.roundToPx().toFloat()
    }
    val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val effect = remember(radiusPx, supported) {
        supported.takeIf { it && radiusPx > 0f }?.let { blurEffect(radiusPx) }
    }
    // 模糊采样层：把对齐后的背景录进本玻璃面大小的 GraphicsLayer，
    // 靠 layer.renderEffect 在合成时模糊（android.graphics.Paint 没有 setRenderEffect，那是 View/RenderNode 的 API，saveLayer+Paint 走不通）
    val blurLayer = rememberGraphicsLayer()
    // 位置用普通 holder 不用 snapshot state：旧实现 position 是
    // mutableStateOf。
    val holder = remember { GlassSampleHolder() }
    val blurEffectValue = effect ?: return this
    val backdropValue = backdrop ?: return this
    return this
        .onGloballyPositioned { holder.position = it.positionInWindow() }
        .drawBehind {
            val layer = backdropValue.layer
            layer.size.takeIf { it != IntSize.Zero } ?: return@drawBehind
            val outline = shape.createOutline(size, layoutDirection, this)
            val path = Path().apply { addOutline(outline) }
            // 采样层只录本玻璃面大小：模糊成本与玻璃面积成正比，
            // 不按全屏算；滚动列表里的卡片也只付自己那块的钱
            val sampleSize = IntSize(
                size.width.roundToInt().coerceAtLeast(1),
                size.height.roundToInt().coerceAtLeast(1),
            )
            val dx = backdropValue.positionInWindow.x - holder.position.x
            val dy = backdropValue.positionInWindow.y - holder.position.y
            // 尺寸/偏移/背景版本都没变就不重录：重组/重绘不等于重采样偏移量化到 32px 档再进 recordKey：
            // 滚动/转场时不对每像素移动重录采样层，模糊后 ≤32px 对齐偏差不可见
            val recordKey = listOf(
                sampleSize,
                (dx / SAMPLE_OFFSET_QUANTUM_PX).roundToInt(),
                (dy / SAMPLE_OFFSET_QUANTUM_PX).roundToInt(),
                backdropValue.recordedKey,
            )
            (holder.recordedKey != recordKey).takeIf { it }?.let {
                holder.recordedKey = recordKey
                blurLayer.renderEffect = blurEffectValue
                blurLayer.record(sampleSize) {
                    withTransform({ translate(dx, dy) }) { drawLayer(layer) }
                }
            }
            clipPath(path) { drawLayer(blurLayer) }
        }
}

/** 玻璃采样状态 holder：非 snapshot state，位置变化不触发重组 */
private class GlassSampleHolder {
    var position: Offset = Offset.Zero
    var recordedKey: Any? = null
}

/** 无真模糊时玻璃底色加重幅度：半透明假玻璃靠它保对比度 */
internal const val GLASS_FALLBACK_ALPHA_BOOST = 0.18f

/** 玻璃采样偏移量化步长（px）：防滚动/转场逐帧重录采样层 */
private const val SAMPLE_OFFSET_QUANTUM_PX = 32f

/** 模糊 RenderEffect：BlurEffect + 轻微饱和度提升（毛玻璃的通透感一半来自饱和度）。 */
private fun blurEffect(radiusPx: Float): RenderEffect {
    val blur = AndroidRenderEffect.createBlurEffect(
        radiusPx,
        radiusPx,
        Shader.TileMode.CLAMP,
    )
    val saturation = AndroidRenderEffect.createColorFilterEffect(
        ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.15f) }),
    )
    return AndroidRenderEffect.createChainEffect(blur, saturation).asComposeRenderEffect()
}

/** 玻璃面最终底色：真模糊在时用用户透明度，降级时加重（半径被用户关掉则尊重原值） */
internal fun resolvedGlassAlpha(
    requested: Float,
    blurOn: Boolean,
    blurRadiusDp: Float,
): Float = when {
    blurOn -> requested
    blurRadiusDp > 0f -> (requested + GLASS_FALLBACK_ALPHA_BOOST).coerceAtMost(0.78f)
    else -> requested
}

/** 玻璃底色合成：请求透明度乘 tint 自身 alpha。不透明 tint 行为不变；
 * 透明 tint 即使降级加重[resolvedGlassAlpha] 也乘出 0，不会被刷成一层黑/白底。 */
internal fun glassTintWithAlpha(tint: Color, alpha: Float): Color =
    tint.copy(alpha = tint.alpha * alpha)

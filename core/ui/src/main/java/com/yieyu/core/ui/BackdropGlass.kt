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

/**
 * 真毛玻璃（backdrop blur）自研实现，不引 Haze：
 *
 * 选型理由：当前 Compose BOM 2024.10.01（UI 1.7.5），Haze 1.x 对应版本线
 * 与这套 BOM 的确切兼容组合没法在无构建环境下验证，且会新增依赖面；
 * 自研只用 1.7 已稳定的 GraphicsLayer 捕获 + API 31 RenderEffect，
 * 行为完全可控。代价：只模糊「登记过的背景层」（全 App 背景 / 播放页流体），
 * 不模糊滚动中路过玻璃下面的列表内容——那需要 Haze 式任意内容捕获，
 * 帧预算也不允许逐项做。玻璃面在背景图/流体上呈现真景深模糊，
 * 这正是自定义主题下要的效果。
 *
 * 原理：
 * - 背景层用 [captureGlassBackdrop] 把自己录进一个全屏 [GraphicsLayer]，
 *   正常绘制照旧（drawLayer），录制只在 key/尺寸变化时重做，不逐帧录；
 * - 玻璃面用 [glassBackdrop] 把背景层按窗口坐标差平移对齐后录进
 *   本面大小的 GraphicsLayer，靠 layer.renderEffect 合成时模糊，
 *   再叠玻璃色底与描边；
 * - RenderEffect 按量化半径 remember 缓存，动画/滚动不重建。
 *
 * 降级：API < 31 没有 RenderEffect，或用户把玻璃模糊半径调到 0，
 * 玻璃面只画半透明底并自动加重底色保对比度（见 Glass.kt），不假装有模糊。
 * 弹窗/底部菜单是独立窗口，窗口坐标与背景层对不齐，这类表面传
 * backdrop=false 走加重底色路径（见 SongActionsSheet）。
 */
class GlassBackdropState internal constructor(
    internal val layer: GraphicsLayer,
) {
    /**
     * 背景层左上角在窗口中的坐标（px）；玻璃面靠它对齐采样。
     * 普通 var 不是 snapshot state：转场/滚动时位置逐帧变，
     * state 写入会逐帧失效绘制并重录采样层（转场抖动源之一）；
     * 采样只在 draw 阶段读最新值即可。
     */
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

/**
 * 把一个背景层登记为玻璃采样源。挂在背景容器上（只挂背景本身，
 * 不要挂包含前景内容的容器，否则玻璃会把自己也录进去）。
 *
 * @param key 背景内容版本：key 或尺寸变化才重录；背景图异步加载完成、
 *   流体漂移档位变化等都要反映到 key 里，否则玻璃采到旧画面。
 * @param underlay 更底层的背景（如播放页流体之下的全 App 背景图）：
 *   录制时先把 underlay 对齐画进来，半透明的本层才不会丢底。
 */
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
        if (state.recordedKey != key || state.recordedSize != layerSize) {
            state.recordedKey = key
            state.recordedSize = layerSize
            state.layer.record(layerSize) {
                if (underlay != null && underlay.layer.size != IntSize.Zero) {
                    val dx = underlay.positionInWindow.x - state.positionInWindow.x
                    val dy = underlay.positionInWindow.y - state.positionInWindow.y
                    withTransform({ translate(dx, dy) }) { drawLayer(underlay.layer) }
                }
                this@drawWithContent.drawContent()
            }
        }
        drawLayer(state.layer)
    }

/**
 * 玻璃面背景：在本元素区域内画模糊后的背景层。
 * 只画模糊采样，玻璃色底/描边/高光由调用方叠（见 GlassSurface）。
 * 不可用（低版本/半径 0/无背景层）时什么都不画，调用方加重底色兜底。
 */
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
        if (supported && radiusPx > 0f) blurEffect(radiusPx) else null
    }
    // 模糊采样层：把对齐后的背景录进本玻璃面大小的 GraphicsLayer，
    // 靠 layer.renderEffect 在合成时模糊（android.graphics.Paint 没有
    // setRenderEffect，那是 View/RenderNode 的 API，saveLayer+Paint 走不通）
    val blurLayer = rememberGraphicsLayer()
    // 位置用普通 holder 不用 snapshot state：旧实现 position 是 mutableStateOf，
    // 转场滑动时 positionInWindow 每帧变 -> 玻璃面每帧重组 + drawBehind
    // 每帧重录采样层，是转场掉帧的来源之一。holder 只在 draw 阶段读，
    // 滑动中图层整体位移、采样内容跟着走（对齐偏差转场后自愈），不重录。
    val holder = remember { GlassSampleHolder() }
    if (effect == null || backdrop == null) return this
    return this
        .onGloballyPositioned { holder.position = it.positionInWindow() }
        .drawBehind {
            val layer = backdrop.layer
            if (layer.size == IntSize.Zero) return@drawBehind
            val outline = shape.createOutline(size, layoutDirection, this)
            val path = Path().apply { addOutline(outline) }
            // 采样层只录本玻璃面大小：模糊成本与玻璃面积成正比，
            // 不按全屏算；滚动列表里的卡片也只付自己那块的钱
            val sampleSize = IntSize(
                size.width.roundToInt().coerceAtLeast(1),
                size.height.roundToInt().coerceAtLeast(1),
            )
            val dx = backdrop.positionInWindow.x - holder.position.x
            val dy = backdrop.positionInWindow.y - holder.position.y
            // 尺寸/偏移/背景版本都没变就不重录：重组/重绘不等于重采样
            // 偏移量化到 32px 档再进 recordKey：滚动/转场时不对每像素
            // 移动重录采样层，模糊后 ≤32px 对齐偏差不可见
            val recordKey = listOf(
                sampleSize,
                (dx / SAMPLE_OFFSET_QUANTUM_PX).roundToInt(),
                (dy / SAMPLE_OFFSET_QUANTUM_PX).roundToInt(),
                backdrop.recordedKey,
            )
            if (holder.recordedKey != recordKey) {
                holder.recordedKey = recordKey
                blurLayer.renderEffect = effect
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

/**
 * 玻璃条背景（底栏这类非卡片面）：模糊采样 + 玻璃色底 + 顶部描边一把梭。
 * 底色不透明度下限与 MiniPlayer 一致，保文字对比度；
 * 无真模糊时底色自动加重（与 GlassSurface 同一降级规则）。
 */
@Composable
fun Modifier.glassBarBackground(): Modifier {
    val tokens = LocalYieYuTokens.current
    val blurOn = glassBlurAvailable()
    val alpha = if (blurOn) {
        maxOf(tokens.glassAlpha, 0.45f)
    } else {
        maxOf(tokens.glassAlpha + GLASS_FALLBACK_ALPHA_BOOST, 0.62f)
    }
    val tint = tokens.glassTint.copy(alpha = alpha)
    val border = tokens.glassBorder
    return this
        .glassBackdrop(RectangleShape)
        .drawBehind {
            drawRect(tint)
            drawRect(border, size = androidx.compose.ui.geometry.Size(size.width, 1.dp.toPx()))
        }
}

/** 无真模糊时玻璃底色加重幅度：半透明假玻璃靠它保对比度 */
internal const val GLASS_FALLBACK_ALPHA_BOOST = 0.18f

/** 玻璃采样偏移量化步长（px）：防滚动/转场逐帧重录采样层 */
private const val SAMPLE_OFFSET_QUANTUM_PX = 32f

/**
 * 模糊 RenderEffect：BlurEffect + 轻微饱和度提升（毛玻璃的通透感一半来自饱和度）。
 * 只在 API 31+ 调用（调用方已门控），半径变化才重建；
 * 挂到 GraphicsLayer.renderEffect 上（Compose 1.7.5 的包装类型，
 * 与 LyricAnimation 同一用法），不要往 android.graphics.Paint 上挂——没这个方法。
 */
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

/**
 * 玻璃底色合成：请求透明度乘 tint 自身 alpha。
 * 不透明 tint 行为不变；透明 tint（如底部播放栏）即使降级加重
 * [resolvedGlassAlpha] 也乘出 0，不会被刷成一层黑/白底。
 */
internal fun glassTintWithAlpha(tint: Color, alpha: Float): Color =
    tint.copy(alpha = tint.alpha * alpha)

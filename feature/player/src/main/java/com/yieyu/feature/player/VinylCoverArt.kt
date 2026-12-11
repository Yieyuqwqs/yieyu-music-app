package com.yieyu.feature.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.Song
import com.yieyu.core.ui.CoverImage
import kotlinx.coroutines.delay

/**
 * 圆形封面（封面模式中央大圆）：尺寸由调用方 [modifier] 决定（近满宽），
 * 内部全部按比例缩放，不再写死 252dp。
 *
 * [vinylDecor] = true 是黑胶形态：唱片纹路 + 中心唱片标 + 唱针落/抬；
 * false 是大图形态：封面整圆铺满旋转（对齐参考截图），无纹路无唱针。
 *
 * - 播放（[isPlaying]=播放意图）时唱片匀速转，暂停停在当前角度不回跳，
 *   恢复续转；角度只在 graphicsLayer 里读，旋转不重组子树；
 * - 唱针播放时落在纹路上，暂停时抬起旋出盘面（约 42°）；
 * - 切歌时唱针短暂抬起再落下 + 盘面轻微缩放脉冲，模拟换碟。
 * 单击/双击手势与大图形态一致（切歌词 / 收藏）。
 */
@Composable
fun VinylCoverArt(
    song: Song?,
    isPlaying: Boolean,
    glow: Color,
    onTap: () -> Unit,
    onDoubleTap: () -> Unit,
    modifier: Modifier = Modifier,
    vinylDecor: Boolean = true,
) {
    val songKey = song?.let { "${it.source.name}|${it.id}" }

    // ---- 唱片旋转：转速 0..1 缓动启停（600ms），角度按帧积分 ----
    // 旧实现暂停 effect 取消即冻住、恢复瞬间全速，启停有台阶感；
    // 现在转速弹簧式爬升/衰减，新输入立刻接管（animateTo 可中断）。
    val angle = remember { Animatable(0f) }
    val spinSpeed = remember { Animatable(0f) }
    LaunchedEffect(isPlaying) {
        spinSpeed.animateTo(
            targetValue = if (isPlaying) 1f else 0f,
            animationSpec = tween(durationMillis = 600, easing = FastOutSlowInEasing),
        )
    }
    // 帧循环只在播放或转速衰减未停时跑：暂停停稳后不再逐帧醒来
    // （旧实现 while(true) 常驻，暂停页也每帧请求 Choreographer）
    LaunchedEffect(isPlaying) {
        var lastMs = -1L
        while (isPlaying || spinSpeed.value > 0.001f) {
            // withFrameMillis 的回调不是挂起上下文，只取帧时间；
            // snapTo 回到协程体里调用
            val frameMs = withFrameMillis { it }
            if (lastMs >= 0L && spinSpeed.value > 0.001f) {
                val dt = (frameMs - lastMs).coerceIn(0L, 50L)
                val next = angle.value +
                    dt.toFloat() * 360f / REVOLUTION_MS * spinSpeed.value
                // 整圈归零避免角度无限累积丢精度（视觉无差）
                angle.snapTo(if (next >= 360f) next - 360f else next)
            }
            lastMs = frameMs
        }
    }

    // ---- 切歌：唱针抬起片刻 + 盘面脉冲；首次进入不演 ----
    var needleLifted by remember { mutableStateOf(false) }
    var firstSong by remember { mutableStateOf(true) }
    val discPulse = remember { Animatable(1f) }
    LaunchedEffect(songKey) {
        if (firstSong) {
            firstSong = false
            return@LaunchedEffect
        }
        needleLifted = true
        discPulse.snapTo(0.96f)
        discPulse.animateTo(1f, spring(dampingRatio = 0.55f, stiffness = 260f))
        delay(NEEDLE_LIFT_MS)
        needleLifted = false
    }

    // 唱针角度：0 = 落针在纹路上，REST = 抬起旋出盘面
    val armAngle by animateFloatAsState(
        targetValue = if (isPlaying && !needleLifted) 0f else ARM_REST_DEG,
        animationSpec = tween(durationMillis = 650, easing = FastOutSlowInEasing),
        label = "tonearm",
    )

    // 切歌封面淡入（与大图形态一致）
    val coverAlpha = remember(song?.coverUrl) { Animatable(0.35f) }
    LaunchedEffect(song?.coverUrl) {
        coverAlpha.animateTo(1f, tween(durationMillis = 350))
    }
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnDoubleTap by rememberUpdatedState(onDoubleTap)

    Box(
        modifier = modifier
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { currentOnTap() },
                    onDoubleTap = { currentOnDoubleTap() },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        // 唱片本体：黑胶形态留出右上唱针旋出空间（228/252），
        // 大图形态封面整圆铺满盒子
        Box(
            modifier = Modifier
                .fillMaxSize(if (vinylDecor) DISC_FRACTION else 1f)
                .graphicsLayer {
                    rotationZ = angle.value
                    scaleX = discPulse.value
                    scaleY = discPulse.value
                    alpha = coverAlpha.value
                }
                .shadow(
                    elevation = 26.dp,
                    shape = CircleShape,
                    ambientColor = glow,
                    spotColor = glow,
                )
                .clip(CircleShape)
                .background(Color(0xFF0A0A0C)),
            contentAlignment = Alignment.Center,
        ) {
            if (vinylDecor) Canvas(Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val radius = size.minDimension / 2f
                // 盘面底：中心微亮的径向渐变，不是一块死黑
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0xFF26262B), Color(0xFF0A0A0C)),
                        center = center,
                        radius = radius,
                    ),
                    radius = radius,
                    center = center,
                )
                // 纹路：一圈圈细环，透明度交替模拟沟槽反光
                var ring = 0
                var r = radius * 0.97f
                while (r > radius * 0.46f) {
                    drawCircle(
                        color = Color.White.copy(
                            alpha = if (ring % 3 == 0) 0.10f else 0.045f,
                        ),
                        radius = r,
                        center = center,
                        style = Stroke(width = 1.dp.toPx()),
                    )
                    r -= radius * 0.045f
                    ring++
                }
                // 两道高光弧：随盘旋转才看得出在转（纯同心圆转起来无感）
                val arcRadius = radius * 0.78f
                val arcTopLeft = Offset(center.x - arcRadius, center.y - arcRadius)
                val arcSize = Size(arcRadius * 2f, arcRadius * 2f)
                drawArc(
                    color = Color.White.copy(alpha = 0.13f),
                    startAngle = -40f,
                    sweepAngle = 55f,
                    useCenter = false,
                    topLeft = arcTopLeft,
                    size = arcSize,
                    style = Stroke(width = radius * 0.16f, cap = StrokeCap.Round),
                )
                drawArc(
                    color = Color.White.copy(alpha = 0.07f),
                    startAngle = 140f,
                    sweepAngle = 55f,
                    useCenter = false,
                    topLeft = arcTopLeft,
                    size = arcSize,
                    style = Stroke(width = radius * 0.16f, cap = StrokeCap.Round),
                )
            }
            if (vinylDecor) {
                // 中心唱片标：封面裁圆（98/228 盘径）
                CoverImage(
                    model = song?.coverUrl,
                    contentDescription = null,
                    modifier = Modifier
                        .fillMaxSize(LABEL_FRACTION)
                        .border(2.dp, glow.copy(alpha = 0.65f), CircleShape),
                    shape = CircleShape,
                )
                // 主轴孔
                Box(
                    Modifier
                        .fillMaxSize(0.04f)
                        .clip(CircleShape)
                        .background(Color(0xFFE8E8EC))
                        .border(1.dp, Color.Black.copy(alpha = 0.35f), CircleShape),
                )
            } else {
                // 大图形态：封面整圆铺满，旋转即截图里的效果
                CoverImage(
                    model = song?.coverUrl,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    shape = CircleShape,
                )
            }
        }

        // 唱针：整层绕右上支点旋转；几何按 252 盒子坐标系标定，
        // Canvas 内按实际盒宽等比缩放，任意尺寸都成立
        if (vinylDecor) Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    rotationZ = armAngle
                    transformOrigin = TransformOrigin(
                        pivotFractionX = ARM_PIVOT_X / BOX_DP,
                        pivotFractionY = ARM_PIVOT_Y / BOX_DP,
                    )
                },
        ) {
            val dp = size.width / BOX_DP
            val pivot = Offset(ARM_PIVOT_X * dp, ARM_PIVOT_Y * dp)
            val needle = Offset(ARM_NEEDLE_X * dp, ARM_NEEDLE_Y * dp)
            val metal = Color(0xFFD7DBE2)
            // 配重：支点反方向短柄 + 重锤
            val tail = pivot + (pivot - needle) * 0.22f
            drawLine(metal.copy(alpha = 0.9f), pivot, tail, 5f * dp, StrokeCap.Round)
            drawCircle(Color(0xFF3A3F47), radius = 9f * dp, center = tail)
            drawCircle(metal.copy(alpha = 0.55f), radius = 9f * dp, center = tail,
                style = Stroke(width = 1.5f * dp))
            // 唱臂
            drawLine(
                color = metal,
                start = pivot,
                end = needle,
                strokeWidth = 4.5f * dp,
                cap = StrokeCap.Round,
            )
            // 唱头：针尖处的小块 + 红点标记
            drawCircle(Color(0xFF22262D), radius = 7f * dp, center = needle)
            drawCircle(Color(0xFFE5484D), radius = 2.6f * dp, center = needle)
            // 支点底座
            drawCircle(Color(0xFF22262D), radius = 13f * dp, center = pivot)
            drawCircle(metal.copy(alpha = 0.8f), radius = 13f * dp, center = pivot,
                style = Stroke(width = 1.5f * dp))
            drawCircle(metal, radius = 4f * dp, center = pivot)
        }
    }
}

/** 一圈时长：真 33 转太快看不清封面标，取慢转的观感速度 */
private const val REVOLUTION_MS = 9_000f

/** 切歌抬针时长 */
private const val NEEDLE_LIFT_MS = 550L

// 唱针几何（dp，252 盒子坐标系）：支点在右上盘外，落针点在纹路中段；
// 抬起旋出 42° 后针尖离开盘面（盘半径 114dp、圆心 126,126）。
private const val BOX_DP = 252f
private const val DISC_FRACTION = 228f / 252f
private const val LABEL_FRACTION = 98f / 228f
private const val ARM_PIVOT_X = 238f
private const val ARM_PIVOT_Y = 18f
private const val ARM_NEEDLE_X = 174f
private const val ARM_NEEDLE_Y = 65f
private const val ARM_REST_DEG = 42f

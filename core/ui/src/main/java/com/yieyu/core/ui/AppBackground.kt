package com.yieyu.core.ui

// ALLOW_VIDEO_WALLPAPER：动态视频壁纸独立静音渲染器（preflight 红线放行标记）

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.content.Intent as AndroidIntent
import android.os.BatteryManager
import android.os.PowerManager
import android.view.TextureView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import com.yieyu.core.domain.model.ThemeSettings
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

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
 *
 * 焦点/缩放/漂移（v5）：焦点先走图片 alignment 裁切（zoom=1 时也生效），
 * 缩放与漂移走内层 graphicsLayer 平移+放大，平移量钳在「不露边」余量内。
 * 漂移只在 [driftActive]（播放中）且 App 在前台、非省电模式时跑，
 * 相位量化到约 8fps 且只在 graphicsLayer 里读，根布局不逐帧重组；
 * 玻璃采样层不跟漂移重录（模糊后 ±2% 偏移不可见，省全屏重录）。
 *
 * @param driftActive 外部给的漂移许可（播放页/根布局传播放意图）；默认 true。
 */
@Composable
fun AppBackground(
    settings: ThemeSettings = ThemeSettings(),
    modifier: Modifier = Modifier,
    driftActive: Boolean = true,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val tokens = LocalYieYuTokens.current
    // 路径有效性按路径 remember：重组（切歌/主题微调）不再每帧 stat 三个文件
    val videoPath = remember(settings.backgroundVideoPath) {
        settings.backgroundVideoPath?.takeIf { File(it).isFile }
    }
    val posterPath = remember(settings.backgroundVideoPosterPath) {
        settings.backgroundVideoPosterPath?.takeIf { File(it).isFile }
    }
    // 视频与图片二选一：视频在时静态层用首帧海报（玻璃采样源 + 兜底），
    // 视频层本身不进玻璃采样（采样不到动态画面，如实降级为海报模糊）
    val imageCandidate = remember(settings.backgroundImagePath) {
        settings.backgroundImagePath?.takeIf { File(it).isFile }
    }
    val imagePath = if (videoPath != null) posterPath else imageCandidate
    val backdropState = rememberGlassBackdropState()
    // 背景图异步加载完成要重录采样层，否则玻璃一直采到加载前的底色
    var imageVersion by remember { mutableIntStateOf(0) }

    // ---- 动态漂移：开关 + 播放中 + 前台 + 非省电，四者齐了才跑 ----
    val driftPhase = remember { Animatable(0f) }
    val driftStep by remember {
        derivedStateOf {
            (driftPhase.value * DRIFT_STEPS).roundToInt() / DRIFT_STEPS.toFloat()
        }
    }
    val foreground = rememberIsForeground()
    val powerSave = rememberIsPowerSaveMode()
    val lowBattery = rememberIsLowBattery()
    val driftRunning = settings.backgroundDriftEnabled && driftActive &&
        foreground && !powerSave
    LaunchedEffect(driftRunning) {
        if (!driftRunning) return@LaunchedEffect
        // 暂停时 effect 取消、相位停在原地；恢复按剩余比例续跑，不跳变
        while (true) {
            val remaining = 1f - driftPhase.value
            if (remaining <= 0.001f) {
                driftPhase.snapTo(0f)
                continue
            }
            driftPhase.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = (DRIFT_PERIOD_MS * remaining).toInt()
                        .coerceAtLeast(1),
                    easing = LinearEasing,
                ),
            )
            driftPhase.snapTo(0f)
        }
    }

    Box(modifier = modifier.fillMaxSize().background(tokens.backgroundBase)) {
        Box(
            Modifier
                .fillMaxSize()
                .captureGlassBackdrop(
                    state = backdropState,
                    key = settings to imageVersion,
                ),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .backgroundImageTransform(
                        focusX = settings.backgroundFocusX,
                        focusY = settings.backgroundFocusY,
                        zoom = settings.backgroundZoom,
                        // 开关关 = 无漂移余量；开着但暂停 = 停在当前相位不跳回
                        driftPhase = {
                            if (settings.backgroundDriftEnabled) driftStep else -1f
                        },
                    ),
            ) {
                if (imagePath != null) {
                    val blurSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    AsyncImage(
                        model = File(imagePath),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        // 焦点裁切：zoom=1 时靠 alignment 把焦点留在画面里
                        alignment = BiasAlignment(
                            horizontalBias = settings.backgroundFocusX * 2f - 1f,
                            verticalBias = settings.backgroundFocusY * 2f - 1f,
                        ),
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
                        // 上限取 1 而非滑杆上限：兜底遮罩可达
                        // MAX_REQUIRED_SCRIM_ALPHA，不能被这层钳回去
                        (tokens.scrimAlpha + 0.15f).coerceAtMost(1f)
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
        }
        if (videoPath != null) {
            // 全 App 共用一层：根布局只建一次，不随页面/转场重建、不参与布局
            VideoWallpaperLayer(
                videoPath = videoPath,
                playing = foreground && !powerSave && !lowBattery,
                modifier = Modifier.fillMaxSize(),
            )
            // scrim 叠在视频之上与静态图同一口径，文字对比度不因视频变亮而丢
            Box(
                Modifier
                    .fillMaxSize()
                    .background(tokens.scrimColor.copy(alpha = tokens.scrimAlpha)),
            )
        }
        CompositionLocalProvider(LocalGlassBackdrop provides backdropState) {
            content()
        }
    }
}

/**
 * 动态视频壁纸层：ExoPlayer + TextureView 静音循环。
 * 分辨率封顶 720p、帧率封顶 30fps 省电；前台播、后台/省电/低电量暂停
 * 露出下层首帧海报。TextureView 中心裁切铺满，不拉伸。
 */
@Composable
private fun VideoWallpaperLayer(
    videoPath: String,
    playing: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val player = remember(videoPath) {
        val trackSelector = DefaultTrackSelector(context).apply {
            parameters = buildUponParameters()
                .setMaxVideoSize(1280, 720)
                .setMaxVideoFrameRate(30)
                .build()
        }
        ExoPlayer.Builder(context)
            .setTrackSelector(trackSelector)
            .build()
            .apply {
                volume = 0f
                repeatMode = Player.REPEAT_MODE_ALL
                setMediaItem(MediaItem.fromUri(File(videoPath).toURI().toString()))
                prepare()
            }
    }
    DisposableEffect(player) {
        onDispose { player.release() }
    }
    LaunchedEffect(player, playing) {
        player.playWhenReady = playing
    }
    AndroidView(
        factory = { ctx ->
            TextureView(ctx).also { view ->
                player.setVideoTextureView(view)
                view.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
                    applyCenterCrop(view, player.videoSize, r - l, b - t)
                }
                player.addListener(object : Player.Listener {
                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        applyCenterCrop(view, videoSize, view.width, view.height)
                    }
                })
            }
        },
        modifier = modifier,
    )
}

private fun applyCenterCrop(
    view: TextureView,
    videoSize: VideoSize,
    viewWidth: Int,
    viewHeight: Int,
) {
    if (viewWidth <= 0 || viewHeight <= 0 ||
        videoSize.width <= 0 || videoSize.height <= 0
    ) {
        return
    }
    val videoAspect = videoSize.width.toFloat() / videoSize.height
    val viewAspect = viewWidth.toFloat() / viewHeight
    val matrix = android.graphics.Matrix()
    if (videoAspect > viewAspect) {
        val scaleX = videoAspect / viewAspect
        matrix.setScale(scaleX, 1f, viewWidth / 2f, viewHeight / 2f)
    } else {
        val scaleY = viewAspect / videoAspect
        matrix.setScale(1f, scaleY, viewWidth / 2f, viewHeight / 2f)
    }
    view.setTransform(matrix)
}

/** 低电量（<20% 且未充电）：视频壁纸暂停用首帧，省电优先 */
@Composable
private fun rememberIsLowBattery(): Boolean {
    val context = LocalContext.current
    var low by remember { mutableStateOf(false) }
    DisposableEffect(context) {
        fun update() {
            val intent = context.registerReceiver(
                null,
                IntentFilter(AndroidIntent.ACTION_BATTERY_CHANGED),
            )
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            low = !charging && level >= 0 && scale > 0 &&
                level * 100 / scale < 20
        }
        update()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) = update()
        }
        context.registerReceiver(
            receiver,
            IntentFilter(AndroidIntent.ACTION_BATTERY_CHANGED),
        )
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }
    return low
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

/**
 * 背景图焦点/缩放/漂移变换（全 App 背景与设置预览共用同一套数学，所见即所得）。
 *
 * - 放大 [zoom] 倍（漂移开启时再乘余量系数，保证平移不露边）；
 * - 焦点平移：把焦点往画面中心拉，但钳在不露边的余量内，
 *   zoom=1 且无漂移时平移为 0，焦点只靠图片 alignment 裁切生效；
 * - [driftPhase] 0..1 为漂移相位（李萨如式慢移，相位 0 时偏移为 0），
 *   负数 = 无漂移。provider 在 graphicsLayer 内读，调用方传状态读取
 *   即可只重绘图层、不重组整棵树。
 */
fun Modifier.backgroundImageTransform(
    focusX: Float,
    focusY: Float,
    zoom: Float,
    driftPhase: () -> Float = { -1f },
): Modifier = graphicsLayer {
    val phase = driftPhase()
    val drifting = phase >= 0f
    val scale = zoom.coerceAtLeast(1f) * if (drifting) DRIFT_HEADROOM else 1f
    scaleX = scale
    scaleY = scale
    val ampX = if (drifting) DRIFT_AMP_X else 0f
    val ampY = if (drifting) DRIFT_AMP_Y else 0f
    val maxTx = ((scale - 1f) / 2f - ampX).coerceAtLeast(0f)
    val maxTy = ((scale - 1f) / 2f - ampY).coerceAtLeast(0f)
    val focusTx = (-(focusX - 0.5f) * scale).coerceIn(-maxTx, maxTx)
    val focusTy = (-(focusY - 0.5f) * scale).coerceIn(-maxTy, maxTy)
    val driftTx = if (drifting) sin(phase * 2f * PI.toFloat()) * ampX else 0f
    val driftTy = if (drifting) sin(phase * 4f * PI.toFloat()) * ampY * 0.5f else 0f
    translationX = (focusTx + driftTx) * size.width
    translationY = (focusTy + driftTy) * size.height
}

/** App 是否在前台（STARTED 及以上）：退后台漂移停，不空转 */
@Composable
private fun rememberIsForeground(): Boolean {
    val owner = LocalLifecycleOwner.current
    var foreground by remember(owner) {
        mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, _ ->
            foreground = owner.lifecycle.currentState
                .isAtLeast(Lifecycle.State.STARTED)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return foreground
}

/** 系统省电模式：开启时漂移停；监听切换广播，进出省电即时生效 */
@Composable
private fun rememberIsPowerSaveMode(): Boolean {
    val context = LocalContext.current
    val powerManager = remember(context) {
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    }
    var powerSave by remember(powerManager) {
        mutableStateOf(powerManager?.isPowerSaveMode == true)
    }
    DisposableEffect(context, powerManager) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                powerSave = powerManager?.isPowerSaveMode == true
            }
        }
        val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }
    return powerSave
}

/** 漂移一整圈时长：极慢，1 分钟一圈才是「呼吸」不是「滑动」 */
private const val DRIFT_PERIOD_MS = 60_000f

/** 相位量化档数：60s / 480 ≈ 8fps 图层更新，步进约 0.02% 屏宽 */
private const val DRIFT_STEPS = 480

/** 漂移余量放大：盖住最大漂移平移（横 1.8% + 纵 0.7%）不露边 */
private const val DRIFT_HEADROOM = 1.08f
private const val DRIFT_AMP_X = 0.018f
private const val DRIFT_AMP_Y = 0.014f

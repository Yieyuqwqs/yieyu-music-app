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
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.util.Log
import android.view.Choreographer
import android.view.TextureView
import android.widget.ImageView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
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
import com.yieyu.core.domain.util.BackgroundImageMagic
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/** 全 App 背景：根布局铺一层，所有 Tab / 播放页 / MiniPlayer 区域共用。 */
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
    val imagePath = listOf(imageCandidate, posterPath)[(videoPath != null).compareTo(false)]
    // 动图魔数判定按路径缓存：组合期不再每次重组开文件读 IO
    val animatedCandidate = remember(imageCandidate) {
        imageCandidate?.takeIf(::isAnimatedImageFile)
    }
    val imageFile = remember(imagePath) { imagePath?.let(::File) }
    val imageAlignment = remember(
        settings.backgroundFocusX, settings.backgroundFocusY,
    ) {
        BiasAlignment(
            horizontalBias = settings.backgroundFocusX * 2f - 1f,
            verticalBias = settings.backgroundFocusY * 2f - 1f,
        )
    }
    val backdropState = rememberGlassBackdropState()
    // 加载完成要重录采样层；写同路径不失效，成功回调重触发不自激重组
    var loadedImagePath by remember { mutableStateOf<String?>(null) }
    val backdropKey = remember(settings, loadedImagePath) {
        settings to loadedImagePath
    }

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
        driftRunning.takeIf { it }?.let {
            // 暂停时 effect 取消、相位停在原地；恢复按剩余比例续跑，不跳变
            while (true) {
                val remaining = (1f - driftPhase.value).takeIf { it > 0.001f }
                    ?: run {
                        driftPhase.snapTo(0f)
                        1f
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
    }

    Box(modifier = modifier.fillMaxSize().background(tokens.backgroundBase)) {
        Box(
            Modifier
                .fillMaxSize()
                .captureGlassBackdrop(
                    state = backdropState,
                    key = backdropKey,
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
                            settings.backgroundDriftEnabled.takeIf { it }
                                ?.let { driftStep } ?: -1f
                        },
                    ),
            ) {
                if (imagePath != null) {
                    val blurSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    AsyncImage(
                        model = imageFile,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        // 焦点裁切：zoom=1 时靠 alignment 把焦点留在画面里
                        alignment = imageAlignment,
                        onSuccess = { loadedImagePath = imagePath },
                        // 背景保持清晰不模糊：只歌词字体做景深羽化
                        modifier = Modifier.fillMaxSize(),
                    )
                    // 遮罩：下限已在 ThemeSettings.normalized 里钳住；
                    // 低版本没模糊时再多压一层，文字才不跟图片细节打架
                    // 低版本无玻璃模糊时多压一层遮罩保可读（背景本身不糊）
                    val scrim = when (blurSupported) {
                        true -> tokens.scrimAlpha
                        false -> (tokens.scrimAlpha + 0.15f).coerceAtMost(1f)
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
        // 动态壁纸总开关关：停解码露首帧/静态图，文件保留
        val dynamicOn = settings.dynamicWallpaperEnabled
        val powerOk = when (settings.dynamicWallpaperPowerSaveEnabled) {
            true -> !powerSave && !lowBattery
            false -> true
        }
        val dynamicPlaying = dynamicOn && foreground && powerOk
        // 动图（GIF/动态 WebP）走系统 ImageDecoder，静态层在下兜底
        val animatedPath = animatedCandidate?.takeIf {
            dynamicOn && videoPath == null
        }
        animatedPath?.let { path ->
            AnimatedWallpaperLayer(
                path = path,
                playing = dynamicPlaying,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                Modifier
                    .fillMaxSize()
                    .background(tokens.scrimColor.copy(alpha = tokens.scrimAlpha)),
            )
        }
        videoPath?.takeIf { dynamicOn }?.let { videoPath ->
            // 全 App 共用一层：根布局只建一次，不随页面/转场重建、不参与布局
            VideoWallpaperLayer(
                videoPath = videoPath,
                playing = dynamicPlaying,
                jankDegradeEnabled =
                    settings.dynamicWallpaperJankDegradeEnabled,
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

/** 动图判定：魔数 GIF/WebP（静态 WebP 解码后不是 AnimatedImageDrawable，
 * 渲染层再判一次，静态图不会被当动图重复画）。 */
private fun isAnimatedImageFile(path: String): Boolean {
    val head = runCatching {
        File(path).inputStream().use { input ->
            val buffer = ByteArray(16)
            val read = input.read(buffer)
            buffer.copyOf(read.coerceAtLeast(0))
        }
    }.getOrNull() ?: return false
    return when (BackgroundImageMagic.detect(head)) {
        BackgroundImageMagic.Format.GIF,
        BackgroundImageMagic.Format.WEBP,
        -> true
        else -> false
    }
}

/** 动图壁纸层：系统 ImageDecoder（API 28+）解 GIF/动态 WebP，清晰铺满；
 * 低版本/解码失败只露下层静态图，不崩不黑。 */
@Composable
private fun AnimatedWallpaperLayer(
    path: String,
    playing: Boolean,
    modifier: Modifier = Modifier,
) {
    val drawable = remember(path) {
        when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.P -> null
            else -> runCatching {
                ImageDecoder.decodeDrawable(
                    ImageDecoder.createSource(File(path)),
                ) as? AnimatedImageDrawable
            }.onFailure {
                Log.w("Wallpaper", "animated decode failed: ${it.message}")
            }.getOrNull()
        }
    }
    DisposableEffect(drawable) {
        onDispose { drawable?.stop() }
    }
    LaunchedEffect(drawable, playing) {
        when {
            drawable == null -> Unit
            playing -> drawable.start()
            else -> drawable.stop()
        }
    }
    drawable?.let { animated ->
        AndroidView(
            factory = { ctx ->
                ImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageDrawable(animated)
                }
            },
            modifier = modifier,
        )
    }
}

/** 动态视频壁纸层：ExoPlayer + TextureView 静音循环，清晰不模糊。
 * 掉帧持续时按阶梯降档（540p/24 → 停动态显首帧），恢复带迟滞；
 * 解码错误停层露首帧海报并记日志，不静默黑屏。 */
@Composable
private fun VideoWallpaperLayer(
    videoPath: String,
    playing: Boolean,
    jankDegradeEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var failed by remember(videoPath) { mutableStateOf(false) }
    var tier by remember(videoPath, jankDegradeEnabled) {
        mutableStateOf(WallpaperTier.FULL)
    }
    // 监测 streak 是普通变量：逐帧只改 holder，tier 真变才写 Compose 状态
    val degrade = remember(videoPath, jankDegradeEnabled) {
        WallpaperDegradeHolder()
    }
    val trackSelector = remember(videoPath) { DefaultTrackSelector(context) }
    val player = remember(videoPath) {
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
    // 档位 → 轨道封顶（STATIC 停播露首帧）
    LaunchedEffect(trackSelector, tier) {
        trackSelector.parameters = trackSelector.buildUponParameters()
            .setMaxVideoSize(
                tier.maxWidth.coerceAtLeast(1), tier.maxHeight.coerceAtLeast(1),
            )
            .setMaxVideoFrameRate(tier.maxFps.coerceAtLeast(1))
            .build()
    }
    // 帧间隔监测：只在真播放且降级开关开时挂 Choreographer
    val monitorActive = playing && jankDegradeEnabled && !failed
    DisposableEffect(monitorActive, degrade) {
        val choreographer = Choreographer.getInstance()
        var lastFrameNs = 0L
        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNs: Long) {
                val last = lastFrameNs
                lastFrameNs = frameTimeNs
                when {
                    last > 0L -> degrade.onFrame(
                        (frameTimeNs - last) / 1_000_000L,
                    ).takeIf { it != tier }?.let { tier = it }
                    else -> Unit
                }
                choreographer.postFrameCallback(this)
            }
        }
        when (monitorActive) {
            true -> choreographer.postFrameCallback(callback)
            false -> Unit
        }
        onDispose { choreographer.removeFrameCallback(callback) }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Log.w("Wallpaper", "video wallpaper failed: ${error.message}")
                failed = true
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    LaunchedEffect(player, playing, failed, tier) {
        player.playWhenReady = playing && !failed &&
            tier != WallpaperTier.STATIC
    }
    when (failed) {
        true -> Unit
        false -> AndroidView(
            factory = { ctx ->
                TextureView(ctx).also { view ->
                    player.setVideoTextureView(view)
                    view.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
                        applyCenterCrop(view, player.videoSize, r - l, b - t)
                    }
                    player.addListener(object : Player.Listener {
                        override fun onVideoSizeChanged(videoSize: VideoSize) {
                            applyCenterCrop(
                                view, videoSize, view.width, view.height,
                            )
                        }
                    })
                }
            },
            modifier = modifier,
        )
    }
}

private fun applyCenterCrop(
    view: TextureView,
    videoSize: VideoSize,
    viewWidth: Int,
    viewHeight: Int,
) {
    (viewWidth > 0 && viewHeight > 0 &&
        videoSize.width > 0 && videoSize.height > 0).takeIf { it }?.let {
        val videoAspect = videoSize.width.toFloat() / videoSize.height
        val viewAspect = viewWidth.toFloat() / viewHeight
        val matrix = android.graphics.Matrix()
        matrix.setScale(
            maxOf(1f, videoAspect / viewAspect),
            maxOf(1f, viewAspect / videoAspect),
            viewWidth / 2f,
            viewHeight / 2f,
        )
        view.setTransform(matrix)
    }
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

/** 无背景图时的绘制底：深字（首开纯白）平白不装饰；浅字渐变 + 三层远山 + 飘雪。 */
@Composable
private fun InkScene(tokens: YieYuTokens) {
    tokens.darkText.takeIf { it }?.let {
        Box(Modifier.fillMaxSize().background(Color.White))
        return
    }
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val base = tokens.backgroundBase
        val accent = tokens.accent

        drawRect(
            brush = Brush.verticalGradient(
                0f to base,
                0.55f to accent.copy(
                    alpha = listOf(0.28f, 0.16f)[tokens.darkText.compareTo(false)],
                ),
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

/** 背景图焦点/缩放/漂移变换（全 App 背景与设置预览共用同一套数学，所见即所得）。 */
fun Modifier.backgroundImageTransform(
    focusX: Float,
    focusY: Float,
    zoom: Float,
    driftPhase: () -> Float = { -1f },
): Modifier = graphicsLayer {
    val phase = driftPhase()
    val drifting = phase >= 0f
    val driftFactor = drifting.compareTo(false).toFloat()
    val scale = zoom.coerceAtLeast(1f) *
        listOf(1f, DRIFT_HEADROOM)[drifting.compareTo(false)]
    scaleX = scale
    scaleY = scale
    val ampX = DRIFT_AMP_X * driftFactor
    val ampY = DRIFT_AMP_Y * driftFactor
    val maxTx = ((scale - 1f) / 2f - ampX).coerceAtLeast(0f)
    val maxTy = ((scale - 1f) / 2f - ampY).coerceAtLeast(0f)
    val focusTx = (-(focusX - 0.5f) * scale).coerceIn(-maxTx, maxTx)
    val focusTy = (-(focusY - 0.5f) * scale).coerceIn(-maxTy, maxTy)
    val driftTx = sin(phase * 2f * PI.toFloat()) * ampX
    val driftTy = sin(phase * 4f * PI.toFloat()) * ampY * 0.5f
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
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else -> {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, filter)
            }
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

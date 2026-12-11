package com.yieyu.feature.player

import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.CoverStyle
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SpectrumStyle
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.FluidBackground
import com.yieyu.core.ui.GlassSurface
import com.yieyu.core.ui.ImmersiveLyrics
import com.yieyu.core.ui.LyricLineUi
import com.yieyu.core.ui.LyricWordUi
import com.yieyu.core.ui.formatDuration
import com.yieyu.core.ui.rememberCoverColor
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

@Composable
fun PlayerRoute(
    onBack: () -> Unit,
    onOpenQueue: () -> Unit,
    onOpenArtist: (Song) -> Unit = {},
    onOpenAlbum: (Song) -> Unit = {},
    viewModel: PlayerViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val themeSettings by viewModel.themeSettings.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val fallback = MaterialTheme.colorScheme.primary
    val coverColor by rememberCoverColor(state.song?.coverUrl, fallback)

    LaunchedEffect(viewModel) {
        viewModel.effect.collect { effect ->
            when (effect) {
                is PlayerEffect.ShowMessage ->
                    Toast.makeText(context, effect.text, Toast.LENGTH_SHORT).show()
            }
        }
    }

    PlayerScreen(
        state = state,
        spectrumFlow = viewModel.spectrum,
        positionFlow = viewModel.positionMs,
        onIntent = viewModel::dispatch,
        onBack = onBack,
        onOpenQueue = onOpenQueue,
        coverColor = coverColor,
        coverStyle = themeSettings.coverStyle,
        spectrumStyle = themeSettings.spectrumStyle,
        onCoverStyleChange = viewModel::setCoverStyle,
        onOpenArtist = onOpenArtist,
        onOpenAlbum = onOpenAlbum,
    )
}

@Composable
fun PlayerScreen(
    state: PlayerUiState,
    spectrumFlow: StateFlow<FloatArray>,
    positionFlow: StateFlow<Long>,
    onIntent: (PlayerIntent) -> Unit,
    onBack: () -> Unit,
    onOpenQueue: () -> Unit,
    coverColor: Color,
    modifier: Modifier = Modifier,
    coverStyle: CoverStyle = CoverStyle.LARGE,
    spectrumStyle: SpectrumStyle = SpectrumStyle.BARS,
    onCoverStyleChange: (CoverStyle) -> Unit = {},
    onOpenArtist: (Song) -> Unit = {},
    onOpenAlbum: (Song) -> Unit = {},
) {
    // 纯歌词形态 = 默认进沉浸歌词；临时点封面/歌词钮切换不改偏好，
    // 只有形态本身变化（设置页/播放页切换钮）才重置到形态默认面
    var showLyrics by androidx.compose.runtime.saveable.rememberSaveable {
        mutableStateOf(coverStyle == CoverStyle.LYRICS_ONLY)
    }
    LaunchedEffect(coverStyle) {
        showLyrics = coverStyle == CoverStyle.LYRICS_ONLY
    }
    var showLyricPoster by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    // 下拉返回位移 / 横滑切歌位移：Animatable 驱动 graphicsLayer，不重组整页
    val offsetY = remember { Animatable(0f) }
    val offsetX = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        // 重新进入播放页时位移归零（下拉退出动画的残留不能带回来）
        offsetY.snapTo(0f)
        offsetX.snapTo(0f)
    }
    val dismissDistancePx = with(density) { 320.dp.toPx() }
    val currentState by rememberUpdatedState(state)
    val currentOnIntent by rememberUpdatedState(onIntent)
    val currentOnBack by rememberUpdatedState(onBack)

    FluidBackground(coverColor = coverColor, isPlaying = state.playWhenReady) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationY = offsetY.value
                    // alpha 分母 dp 化：不同密度下淡出节奏一致
                    alpha = (1f - offsetY.value / dismissDistancePx).coerceIn(0.3f, 1f)
                }
                .padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 手势区只覆盖上半区（封面/歌词/标题），避开底部控制区：
            // 在进度条/按钮上横滑不会误切歌。歌词列表的纵向滚动由子级先消费。
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .pointerInput(Unit) {
                        val swipeThreshold = 56.dp.toPx()
                        val dismissThreshold = 96.dp.toPx()
                        val flingVelocity = 800.dp.toPx()
                        var lockedAxis = 0 // 0 未锁定 1 横（切歌） 2 纵（下拉返回）
                        var totalX = 0f
                        var totalY = 0f
                        var thresholdFired = false
                        val tracker = VelocityTracker()
                        detectDragGestures(
                            onDragStart = { start ->
                                lockedAxis = 0
                                totalX = 0f
                                totalY = 0f
                                thresholdFired = false
                                tracker.resetTracking()
                                tracker.addPosition(0L, start)
                            },
                            onDragEnd = {
                                val velocity = tracker.calculateVelocity()
                                val s = currentState
                                when (lockedAxis) {
                                    1 -> {
                                        val goNext = offsetX.value < -swipeThreshold ||
                                            (velocity.x < -flingVelocity &&
                                                offsetX.value < -24.dp.toPx())
                                        val goPrevious = offsetX.value > swipeThreshold ||
                                            (velocity.x > flingVelocity &&
                                                offsetX.value > 24.dp.toPx())
                                        when {
                                            goNext && s.hasNext -> {
                                                haptic.performHapticFeedback(
                                                    HapticFeedbackType.LongPress,
                                                )
                                                currentOnIntent(PlayerIntent.Next)
                                            }
                                            goPrevious && s.hasPrevious -> {
                                                haptic.performHapticFeedback(
                                                    HapticFeedbackType.LongPress,
                                                )
                                                currentOnIntent(PlayerIntent.Previous)
                                            }
                                        }
                                        scope.launch {
                                            offsetX.animateTo(
                                                0f,
                                                spring(
                                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                                    stiffness = Spring.StiffnessMediumLow,
                                                ),
                                                initialVelocity = velocity.x,
                                            )
                                        }
                                    }
                                    2 -> {
                                        val shouldDismiss = offsetY.value > dismissThreshold ||
                                            (velocity.y > flingVelocity &&
                                                offsetY.value > 32.dp.toPx())
                                        if (shouldDismiss) {
                                            // 成功退出：先滑出再返回，动画衔接不跳变
                                            scope.launch {
                                                offsetY.animateTo(
                                                    dismissDistancePx,
                                                    tween(durationMillis = 180),
                                                )
                                                currentOnBack()
                                                delay(400)
                                                offsetY.snapTo(0f)
                                            }
                                        } else {
                                            scope.launch {
                                                offsetY.animateTo(
                                                    0f,
                                                    spring(
                                                        dampingRatio =
                                                            Spring.DampingRatioMediumBouncy,
                                                        stiffness = Spring.StiffnessMediumLow,
                                                    ),
                                                    initialVelocity = velocity.y,
                                                )
                                            }
                                        }
                                    }
                                }
                            },
                            onDragCancel = {
                                scope.launch { offsetX.animateTo(0f, spring()) }
                                scope.launch { offsetY.animateTo(0f, spring()) }
                            },
                        ) { change, dragAmount ->
                            tracker.addPosition(change.uptimeMillis, change.position)
                            totalX += dragAmount.x
                            totalY += dragAmount.y
                            if (lockedAxis == 0) {
                                // 方向锁定防对角误触：占优轴赢，另一轴全程忽略
                                lockedAxis = if (abs(totalX) >= abs(totalY)) 1 else 2
                            }
                            val s = currentState
                            when (lockedAxis) {
                                1 -> {
                                    // 内容跟手；队列到头阻尼（只跟 1/3 手）
                                    val damped = when {
                                        totalX < 0f && !s.hasNext -> totalX * 0.35f
                                        totalX > 0f && !s.hasPrevious -> totalX * 0.35f
                                        else -> totalX
                                    }
                                    val capped = damped.coerceIn(
                                        -160.dp.toPx(),
                                        160.dp.toPx(),
                                    )
                                    scope.launch { offsetX.snapTo(capped) }
                                    if (!thresholdFired && abs(capped) >= swipeThreshold) {
                                        thresholdFired = true
                                        haptic.performHapticFeedback(
                                            HapticFeedbackType.TextHandleMove,
                                        )
                                    }
                                }
                                2 -> {
                                    // 只认下拉；超过阈值后橡皮筋阻尼
                                    val raw = totalY.coerceAtLeast(0f)
                                    val damped = if (raw <= dismissThreshold) {
                                        raw
                                    } else {
                                        dismissThreshold + (raw - dismissThreshold) * 0.5f
                                    }
                                    scope.launch { offsetY.snapTo(damped) }
                                    if (!thresholdFired && damped >= dismissThreshold) {
                                        thresholdFired = true
                                        haptic.performHapticFeedback(
                                            HapticFeedbackType.TextHandleMove,
                                        )
                                    }
                                }
                            }
                            change.consume()
                        }
                    },
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { translationX = offsetX.value },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    TopBar(
                        state = state,
                        onToggleFavorite = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onIntent(PlayerIntent.ToggleFavorite(state.song))
                        },
                        onBack = onBack,
                    )

                    if (showLyrics) {
                        if (coverStyle == CoverStyle.LYRICS_ONLY) {
                            // 纯歌词形态：无封面，顶部留歌名/歌手，底部留频谱
                            MarqueeText(
                                text = state.song?.title ?: "未在播放",
                                style = MaterialTheme.typography.titleLarge,
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                modifier = Modifier.fillMaxWidth()
                                    .padding(top = 10.dp),
                            )
                            Text(
                                text = state.song?.artist ?: "去搜索页挑一首歌",
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color.White.copy(alpha = 0.66f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        ImmersiveLyricsLeaf(
                            state = state,
                            positionFlow = positionFlow,
                            onIntent = onIntent,
                            modifier = Modifier.weight(1f),
                        )
                        if (coverStyle == CoverStyle.LYRICS_ONLY) {
                            SpectrumLeaf(spectrumFlow, spectrumStyle)
                            Spacer(Modifier.height(8.dp))
                        }
                    } else {
                        Spacer(Modifier.weight(0.35f))
                        if (coverStyle == CoverStyle.VINYL) {
                            VinylCoverArt(
                                song = state.song,
                                // 唱针/旋转跟播放意图：点暂停立刻抬针停转
                                isPlaying = state.playWhenReady,
                                glow = coverColor,
                                onTap = { showLyrics = true },
                                onDoubleTap = {
                                    haptic.performHapticFeedback(
                                        HapticFeedbackType.LongPress,
                                    )
                                    onIntent(PlayerIntent.ToggleFavorite(state.song))
                                },
                            )
                        } else {
                            CoverArt(
                                song = state.song,
                                isPlaying = state.isPlaying,
                                glow = coverColor,
                                onTap = { showLyrics = true },
                                onDoubleTap = {
                                    haptic.performHapticFeedback(
                                        HapticFeedbackType.LongPress,
                                    )
                                    onIntent(PlayerIntent.ToggleFavorite(state.song))
                                },
                            )
                        }
                        Spacer(Modifier.height(26.dp))
                        MarqueeText(
                            text = state.song?.title ?: "未在播放",
                            style = MaterialTheme.typography.headlineSmall,
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(4.dp))
                        val playingSong = state.song
                        if (playingSong != null) {
                            // 歌手名/专辑名可点进详情页（没 id 靠名字降级搜）
                            com.yieyu.core.ui.ArtistAlbumText(
                                song = playingSong,
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color.White.copy(alpha = 0.66f),
                                linkColor = Color.White.copy(alpha = 0.92f),
                                onOpenArtist = onOpenArtist,
                                onOpenAlbum = onOpenAlbum,
                            )
                        } else {
                            Text(
                                text = "去搜索页挑一首歌",
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color.White.copy(alpha = 0.66f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.height(18.dp))
                        LyricWindowLeaf(
                            state = state,
                            positionFlow = positionFlow,
                            onIntent = onIntent,
                        )
                        Spacer(Modifier.height(12.dp))
                        // 频谱在叶子节点收集（20fps），整页不跟着重组
                        SpectrumLeaf(spectrumFlow, spectrumStyle)
                        Spacer(Modifier.weight(0.4f))
                    }
                }
            }

            if (state.lyricFailed) {
                TextButton(onClick = { onIntent(PlayerIntent.RetryLyric) }) {
                    Text("歌词加载失败 · 点击重试", color = Color.White.copy(alpha = 0.8f))
                }
            }

            state.audioDebug?.let { line ->
                Text(
                    text = "音频自检：$line",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.55f),
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp),
                )
            }
            state.error?.let { message ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFF9A9A),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { onIntent(PlayerIntent.Retry) }) {
                        Text("重试", color = Color.White)
                    }
                }
            }

            GlassSurface(
                modifier = Modifier.fillMaxWidth(),
                tint = Color.White,
                alpha = 0.16f,
                shape = RoundedCornerShape(26.dp),
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    ProgressSection(
                        state = state,
                        positionFlow = positionFlow,
                        onIntent = onIntent,
                    )
                    PlaybackFeatureStatus(state)
                    ControlSection(state = state, onIntent = onIntent)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = { onIntent(PlayerIntent.CyclePlayMode) }) {
                            Icon(
                                imageVector = state.playMode.icon(),
                                contentDescription = state.playMode.label,
                                tint = Color.White.copy(alpha = 0.85f),
                            )
                        }
                        IconButton(onClick = { onCoverStyleChange(coverStyle.next()) }) {
                            Icon(
                                imageVector = Icons.Filled.Album,
                                contentDescription = "封面形态：${coverStyle.label}，点按切换",
                                tint = Color.White.copy(alpha = 0.85f),
                            )
                        }
                        IconButton(onClick = { showLyrics = !showLyrics }) {
                            Icon(
                                imageVector = Icons.Filled.Subtitles,
                                contentDescription = "歌词",
                                tint = Color.White.copy(alpha = 0.85f),
                            )
                        }
                        IconButton(
                            onClick = { showLyricPoster = true },
                            enabled = state.hasMedia && state.lyric.lines.isNotEmpty(),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Image,
                                contentDescription = "歌词海报",
                                tint = Color.White.copy(
                                    alpha = if (
                                        state.hasMedia &&
                                        state.lyric.lines.isNotEmpty()
                                    ) {
                                        0.85f
                                    } else {
                                        0.35f
                                    },
                                ),
                            )
                        }
                        IconButton(onClick = { onIntent(PlayerIntent.ToggleTuning) }) {
                            Icon(
                                imageVector = Icons.Filled.Tune,
                                contentDescription = "音质与增益",
                                tint = Color.White.copy(alpha = 0.85f),
                            )
                        }
                        IconButton(onClick = onOpenQueue) {
                            Icon(
                                imageVector = Icons.Filled.QueueMusic,
                                contentDescription = "播放队列",
                                tint = Color.White.copy(alpha = 0.85f),
                            )
                        }
                    }
                }
            }

            if (state.showTuning) {
                TuningDialog(state = state, onIntent = onIntent)
            }

            if (showLyricPoster) {
                LyricPosterDialog(
                    state = state,
                    positionFlow = positionFlow,
                    coverColor = coverColor,
                    onDismiss = { showLyricPoster = false },
                )
            }

            if (state.showEqEditor) {
                EqEditor(
                    gains = state.eqGains,
                    enabled = state.eqEnabled,
                    preset = state.eqPreset,
                    customName = state.eqCustomName,
                    customPresets = state.customEqPresets,
                    onGainsChanged = { gains, commit ->
                        onIntent(PlayerIntent.EqGainsChanged(gains, commit))
                    },
                    onEnabled = { onIntent(PlayerIntent.EqEnabledChanged(it)) },
                    onPreset = { onIntent(PlayerIntent.EqPresetChanged(it)) },
                    onCustomApplied = { onIntent(PlayerIntent.EqCustomApplied(it)) },
                    onSaveCustom = { onIntent(PlayerIntent.EqCustomSaveRequested(it)) },
                    onDeleteCustom = { onIntent(PlayerIntent.EqCustomDeleted(it)) },
                    onResetGains = { onIntent(PlayerIntent.ResetEqGains) },
                    onClose = { onIntent(PlayerIntent.ToggleEqEditor) },
                )
            }

            Spacer(Modifier.height(18.dp))
        }
    }
}

@Composable
private fun TopBar(
    state: PlayerUiState,
    onToggleFavorite: () -> Unit,
    onBack: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "返回",
                tint = Color.White.copy(alpha = 0.9f),
            )
        }
        Spacer(Modifier.weight(1f))
        if (state.isBuffering || state.isQualitySwitching) {
            BufferingSpinner(color = Color.White.copy(alpha = 0.8f), size = 14.dp)
            Spacer(Modifier.width(6.dp))
        }
        Text(
            // 暂停时不能还写「正在播放」：文案按真实状态
            text = when {
                state.song == null -> "未在播放"
                state.isQualitySwitching -> "切换音质中…"
                state.isBuffering -> "缓冲中…"
                state.error != null -> "播放出错"
                state.isPlaying -> "正在播放"
                state.playWhenReady -> "缓冲中…"
                else -> "已暂停"
            },
            style = MaterialTheme.typography.labelLarge,
            color = Color.White.copy(alpha = 0.66f),
        )
        Spacer(Modifier.weight(1f))
        IconButton(onClick = onToggleFavorite, enabled = state.hasMedia) {
            Icon(
                imageVector = if (state.isFavorite) {
                    Icons.Filled.Favorite
                } else {
                    Icons.Filled.FavoriteBorder
                },
                contentDescription = if (state.isFavorite) "取消收藏" else "收藏",
                tint = if (state.isFavorite) {
                    Color(0xFFFF6B8A)
                } else {
                    Color.White.copy(alpha = 0.8f)
                },
            )
        }
    }
}

@Composable
private fun CoverArt(
    song: Song?,
    isPlaying: Boolean,
    glow: Color,
    onTap: () -> Unit,
    onDoubleTap: () -> Unit,
) {
    val scale by animateFloatAsState(
        targetValue = if (isPlaying) 1.02f else 1f,
        animationSpec = tween(900),
        label = "cover-scale",
    )
    // 切歌封面淡入（CoverImage 负责占位，这里补淡入过渡）
    val coverAlpha = remember(song?.coverUrl) { Animatable(0.35f) }
    LaunchedEffect(song?.coverUrl) {
        coverAlpha.animateTo(1f, tween(durationMillis = 350))
    }
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnDoubleTap by rememberUpdatedState(onDoubleTap)

    Box(
        modifier = Modifier
            .size(252.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = coverAlpha.value
            }
            .shadow(
                elevation = 26.dp,
                shape = RoundedCornerShape(28.dp),
                ambientColor = glow,
                spotColor = glow,
            )
            .clip(RoundedCornerShape(28.dp))
            // 单击切歌词 / 双击收藏
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { currentOnTap() },
                    onDoubleTap = { currentOnDoubleTap() },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        CoverImage(
            model = song?.coverUrl,
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            shape = RoundedCornerShape(28.dp),
        )
    }
}

/** 沉浸歌词叶子：逐 tick 只重组歌词子树，整页不动 */
@Composable
private fun ImmersiveLyricsLeaf(
    state: PlayerUiState,
    positionFlow: StateFlow<Long>,
    onIntent: (PlayerIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val positionMs by positionFlow.collectAsStateWithLifecycle()
    val lines = remember(state.lyric) {
        state.lyric.lines.map { line ->
            LyricLineUi(
                timeMs = line.timeMs,
                text = line.text,
                translation = line.translation,
                roma = line.roma,
                words = line.words.map { LyricWordUi(it.text, it.startMs, it.durationMs) },
            )
        }
    }
    ImmersiveLyrics(
        lines = lines,
        positionMs = positionMs,
        modifier = modifier,
        isPlaying = state.isPlaying,
        onLineClick = { onIntent(PlayerIntent.SeekCommit(it)) },
    )
}

/** 歌词窗叶子：同上，position 只在这里收集 */
@Composable
private fun LyricWindowLeaf(
    state: PlayerUiState,
    positionFlow: StateFlow<Long>,
    onIntent: (PlayerIntent) -> Unit,
) {
    val positionMs by positionFlow.collectAsStateWithLifecycle()
    LyricWindow(
        lyric = state.lyric,
        positionMs = positionMs,
        height = 132.dp,
        isPlaying = state.isPlaying,
        onLineClick = { onIntent(PlayerIntent.SeekCommit(it)) },
    )
}

@Composable
private fun ProgressSection(
    state: PlayerUiState,
    positionFlow: StateFlow<Long>,
    onIntent: (PlayerIntent) -> Unit,
) {
    val duration = state.durationMs.coerceAtLeast(1L)
    val tickPositionMs by positionFlow.collectAsStateWithLifecycle()
    // tick 插值成连续进度，进度条/时间不跳格
    val smoothPositionMs = rememberInterpolatedPositionMs(tickPositionMs, state.isPlaying)
    // 拖进度本地状态：拖动中不派发 intent、不被 tick 回弹，松手才 seek
    val songKey = state.song?.let { "${it.source.name}|${it.id}" }
    var dragMs by remember(songKey) { mutableStateOf<Long?>(null) }
    val displayMs = (dragMs ?: smoothPositionMs).coerceIn(0L, duration)

    CapsuleSlider(
        value = displayMs.toFloat(),
        onValueChange = { dragMs = it.toLong() },
        onValueChangeFinished = {
            dragMs?.let { onIntent(PlayerIntent.SeekCommit(it)) }
            dragMs = null
        },
        valueRange = 0f..duration.toFloat(),
        enabled = state.hasMedia && state.durationMs > 0L,
        activeColor = Color.White,
        trackColor = Color.White.copy(alpha = 0.28f),
        thumbColor = Color.White,
        modifier = Modifier.fillMaxWidth(),
    )

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            text = formatDuration(displayMs),
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.6f),
        )
        Text(
            text = formatDuration(state.durationMs),
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.6f),
        )
    }
}

@Composable
private fun ControlSection(state: PlayerUiState, onIntent: (PlayerIntent) -> Unit) {
    val haptic = LocalHapticFeedback.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onIntent(PlayerIntent.Previous)
            },
            enabled = state.hasPrevious,
            modifier = Modifier.size(56.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.SkipPrevious,
                contentDescription = "上一首",
                tint = Color.White.copy(alpha = if (state.hasPrevious) 1f else 0.35f),
                modifier = Modifier.size(34.dp),
            )
        }
        Spacer(Modifier.width(18.dp))
        FilledIconButton(
            onClick = { onIntent(PlayerIntent.TogglePlay) },
            enabled = state.hasMedia,
            modifier = Modifier.size(68.dp),
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = Color.White.copy(alpha = 0.92f),
                contentColor = Color(0xFF0B0E14),
            ),
        ) {
            if (state.isBuffering) {
                // 缓冲中 spinner 占播放键（仍可点暂停）
                BufferingSpinner(color = Color(0xFF0B0E14), size = 30.dp)
            } else {
                Icon(
                    imageVector = if (state.playWhenReady) {
                        Icons.Filled.Pause
                    } else {
                        Icons.Filled.PlayArrow
                    },
                    contentDescription = if (state.playWhenReady) "暂停" else "播放",
                    modifier = Modifier.size(36.dp),
                )
            }
        }
        Spacer(Modifier.width(18.dp))
        IconButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onIntent(PlayerIntent.Next)
            },
            enabled = state.hasNext,
            modifier = Modifier.size(56.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.SkipNext,
                contentDescription = "下一首",
                tint = Color.White.copy(alpha = if (state.hasNext) 1f else 0.35f),
                modifier = Modifier.size(34.dp),
            )
        }
    }
}

@Composable
private fun SpectrumLeaf(
    spectrumFlow: StateFlow<FloatArray>,
    style: SpectrumStyle = SpectrumStyle.BARS,
) {
    val spectrum by spectrumFlow.collectAsStateWithLifecycle()
    // 环形需要纵向空间才成环，其余样式保持原 48dp 不挤版式
    SpectrumView(
        bins = spectrum,
        style = style,
        barHeight = if (style == SpectrumStyle.RING) 104.dp else 48.dp,
    )
}


/** 倍速/变调/定时/A-B 状态行：有任一生效才显示，不占地方 */
@Composable
private fun PlaybackFeatureStatus(state: PlayerUiState) {
    val parts = buildList {
        if (kotlin.math.abs(state.speed - 1f) > 0.01f) {
            add(String.format(java.util.Locale.US, "%.2fx", state.speed))
        }
        if (state.pitchSemitones != 0) {
            add(
                if (state.pitchSemitones > 0) {
                    "+" + state.pitchSemitones + " 半音"
                } else {
                    state.pitchSemitones.toString() + " 半音"
                },
            )
        }
        when {
            state.sleepAfterCurrent -> add("播完本曲停")
            state.sleepRemainingMs != null -> add(
                "定时 " + formatDuration(state.sleepRemainingMs),
            )
        }
        if (state.abLoopA != null && state.abLoopB != null) {
            add(
                "A-B " + formatDuration(state.abLoopA) +
                    "-" + formatDuration(state.abLoopB),
            )
        } else if (state.abLoopA != null) {
            add("A=" + formatDuration(state.abLoopA))
        }
    }
    if (parts.isEmpty()) return
    Text(
        text = parts.joinToString(" · "),
        style = MaterialTheme.typography.labelSmall,
        color = Color.White.copy(alpha = 0.75f),
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
    )
}

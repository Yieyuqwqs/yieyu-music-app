package com.yieyu.feature.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.GlassSurface
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import com.yieyu.core.ui.rememberCoverColor
import kotlin.math.abs
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** 全局底部迷你播放条：毛玻璃 + 封面色渐变 + 进度线；横滑切歌、上滑展开 */
@Composable
fun MiniPlayerRoute(
    onOpenPlayer: () -> Unit,
    viewModel: MiniPlayerViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val fallback = MaterialTheme.colorScheme.primary
    val coverColor by rememberCoverColor(state.song?.coverUrl, fallback)

    AnimatedVisibility(
        visible = state.song != null,
        enter = slideInVertically { it / 2 },
        exit = slideOutVertically { it / 2 },
    ) {
        MiniPlayer(
            state = state,
            positionFlow = viewModel.positionMs,
            coverColor = coverColor,
            onIntent = viewModel::dispatch,
            onOpen = onOpenPlayer,
        )
    }
}

@Composable
private fun MiniPlayer(
    state: MiniPlayerUiState,
    positionFlow: StateFlow<Long>,
    coverColor: Color,
    onIntent: (MiniPlayerIntent) -> Unit,
    onOpen: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val offsetX = remember { Animatable(0f) }
    val offsetY = remember { Animatable(0f) }
    // 手势回调读最新状态，pointerInput 不因状态变化重启（重启会掐断进行中的拖动）
    val currentState by rememberUpdatedState(state)
    val currentOnOpen by rememberUpdatedState(onOpen)
    val currentOnIntent by rememberUpdatedState(onIntent)

    // 对比度兜底：底色用与文字反相的玻璃色且不透明度有下限，
    // 不再拿封面色当底配白字（浅色封面时对比度只有 ~2.4:1）；
    // 封面色只用在进度条上点缀
    GlassSurface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .graphicsLayer {
                translationX = offsetX.value
                translationY = offsetY.value
            }
            .pointerInput(Unit) {
                val swipeThreshold = 56.dp.toPx()
                val openThreshold = 48.dp.toPx()
                val flingVelocity = 700.dp.toPx()
                var lockedAxis = 0 // 0 未锁定 1 横 2 纵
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
                                    (velocity.x < -flingVelocity && offsetX.value < -24.dp.toPx())
                                val goPrevious = offsetX.value > swipeThreshold ||
                                    (velocity.x > flingVelocity && offsetX.value > 24.dp.toPx())
                                when {
                                    goNext && s.hasNext -> {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        currentOnIntent(MiniPlayerIntent.Next)
                                    }
                                    goPrevious && s.hasPrevious -> {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        currentOnIntent(MiniPlayerIntent.Previous)
                                    }
                                }
                            }
                            2 -> {
                                val shouldOpen = offsetY.value < -openThreshold ||
                                    (velocity.y < -flingVelocity && offsetY.value < -20.dp.toPx())
                                if (shouldOpen) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    currentOnOpen()
                                }
                            }
                        }
                        scope.launch {
                            offsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
                        }
                        scope.launch {
                            offsetY.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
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
                        // 方向锁定：先占优的轴赢，对角拖动不横竖串扰
                        lockedAxis = if (abs(totalX) >= abs(totalY)) 1 else 2
                    }
                    val s = currentState
                    when (lockedAxis) {
                        1 -> {
                            // 队列到头阻尼：没有下一首还往左滑只跟 1/3 手
                            val damped = when {
                                totalX < 0f && !s.hasNext -> totalX * 0.35f
                                totalX > 0f && !s.hasPrevious -> totalX * 0.35f
                                else -> totalX
                            }
                            val capped = damped.coerceIn(-120.dp.toPx(), 120.dp.toPx())
                            scope.launch { offsetX.snapTo(capped) }
                            if (!thresholdFired && abs(capped) >= swipeThreshold) {
                                thresholdFired = true
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                        2 -> {
                            // 只认上滑展开；下滑不跟手（底部条下滑无语义）
                            val damped = (totalY.coerceAtMost(0f) * 0.6f)
                                .coerceAtLeast(-72.dp.toPx())
                            scope.launch { offsetY.snapTo(damped) }
                            if (!thresholdFired && damped <= -openThreshold * 0.6f) {
                                thresholdFired = true
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                    }
                    change.consume()
                }
            },
        shape = RoundedCornerShape(24.dp),
        tint = tokens.glassTint,
        alpha = maxOf(tokens.glassAlpha, 0.55f),
        borderAlpha = 0.5f,
    ) {
        Column {
            MiniProgressLeaf(
                positionFlow = positionFlow,
                durationMs = state.durationMs,
                isPlaying = state.isPlaying,
                speed = state.speed,
                songKey = state.song?.let { "${it.source.name}|${it.id}" },
                color = coverColor,
                trackColor = tokens.onGlass.copy(alpha = 0.22f),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpen)
                    .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CoverImage(
                    model = state.song?.coverUrl,
                    contentDescription = null,
                    modifier = Modifier.size(42.dp),
                    shape = YieYuShapes.small,
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    MarqueeText(
                        text = state.song?.title.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.onGlass,
                    )
                    Text(
                        text = state.song?.artist.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.onGlassVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                // 上一首禁用规则与播放页统一：hasPrevious 为准
                IconButton(
                    onClick = { onIntent(MiniPlayerIntent.Previous) },
                    enabled = state.hasPrevious,
                ) {
                    Icon(
                        imageVector = Icons.Filled.SkipPrevious,
                        contentDescription = "上一首",
                        tint = tokens.onGlass.copy(alpha = if (state.hasPrevious) 0.92f else 0.35f),
                    )
                }
                IconButton(onClick = { onIntent(MiniPlayerIntent.TogglePlay) }) {
                    if (state.isBuffering) {
                        BufferingSpinner(color = tokens.onGlass)
                    } else {
                        Icon(
                            imageVector = if (state.playWhenReady) {
                                Icons.Filled.Pause
                            } else {
                                Icons.Filled.PlayArrow
                            },
                            contentDescription = if (state.playWhenReady) "暂停" else "播放",
                            tint = tokens.onGlass,
                        )
                    }
                }
                IconButton(
                    onClick = { onIntent(MiniPlayerIntent.Next) },
                    enabled = state.hasNext,
                ) {
                    Icon(
                        imageVector = Icons.Filled.SkipNext,
                        contentDescription = "下一首",
                        tint = tokens.onGlass.copy(alpha = if (state.hasNext) 0.92f else 0.35f),
                    )
                }
            }
            state.error?.let { message ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 8.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { onIntent(MiniPlayerIntent.Retry) }) {
                        Text("重试")
                    }
                }
            }
        }
    }
}

/** 进度线叶子：单一时钟帧级外推，只重组这一条线，MiniPlayer 本体不动 */
@Composable
private fun MiniProgressLeaf(
    positionFlow: StateFlow<Long>,
    durationMs: Long,
    isPlaying: Boolean,
    speed: Float,
    songKey: String?,
    color: Color,
    trackColor: Color,
) {
    val smoothMs = rememberSmoothPositionState(
        positionFlow = positionFlow,
        isPlaying = isPlaying,
        speed = speed,
        resetKey = songKey,
    ).value
    val progress = if (durationMs > 0L) {
        (smoothMs.toFloat() / durationMs).coerceIn(0f, 1f)
    } else {
        0f
    }
    LinearProgressIndicator(
        progress = { progress },
        modifier = Modifier
            .fillMaxWidth()
            .height(2.dp)
            .padding(horizontal = 22.dp),
        color = color,
        trackColor = trackColor,
    )
}

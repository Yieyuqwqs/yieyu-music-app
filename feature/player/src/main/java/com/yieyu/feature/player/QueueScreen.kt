package com.yieyu.feature.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.Song
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.YieYuShapes
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

@Composable
fun QueueRoute(
    onBack: () -> Unit,
    viewModel: QueueViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    QueueScreen(state = state, onIntent = viewModel::dispatch, onBack = onBack)
}

@Composable
fun QueueScreen(
    state: QueueUiState,
    onIntent: (QueueIntent) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    var showClearConfirm by remember { mutableStateOf(false) }

    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = state.currentIndex.coerceAtLeast(0),
    )
    // 用户手动滚动过就不再自动跟随抢位置；点「定位当前」才恢复
    var userBrowsing by remember { mutableStateOf(false) }
    var programmaticScroll by remember { mutableStateOf(false) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            (scrolling && !programmaticScroll).takeIf { it }
                ?.let { userBrowsing = true }
        }
    }
    LaunchedEffect(state.currentIndex) {
        (userBrowsing || listState.isScrollInProgress).takeIf { it }
            ?.let { return@LaunchedEffect }
        state.currentIndex.takeIf { it !in state.queue.indices }
            ?.let { return@LaunchedEffect }
        val visible = listState.layoutInfo.visibleItemsInfo.any { it.index == state.currentIndex }
        visible.takeUnless { it }?.let {
            programmaticScroll = true
            try {
                listState.animateScrollToItem(state.currentIndex)
            } finally {
                programmaticScroll = false
            }
        }
    }

    // 拖拽排序状态：正在拖的下标 + 视觉位移（跨行时派发 Move 并回收位移）
    var draggingIndex by remember { mutableIntStateOf(-1) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    var itemHeightPx by remember { mutableFloatStateOf(0f) }
    val currentState by rememberUpdatedState(state)
    val currentOnIntent by rememberUpdatedState(onIntent)

    // 同一首歌在队列里出现多次也要有稳定 key：按出现次序编号
    val itemKeys = remember(state.queue) {
        val counts = mutableMapOf<String, Int>()
        state.queue.map { song ->
            val base = "${song.source.name}|${song.id}"
            val occurrence = counts.getOrDefault(base, 0)
            counts[base] = occurrence + 1
            "$base#$occurrence"
        }
    }

    Column(modifier = modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp, start = 4.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Text(
                text = "播放队列",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${state.queue.size} 首",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            IconButton(
                onClick = {
                    userBrowsing = false
                    val target = currentState.currentIndex
                    target.takeIf { it in currentState.queue.indices }?.let {
                        scope.launch {
                            programmaticScroll = true
                            try {
                                listState.animateScrollToItem(target)
                            } finally {
                                programmaticScroll = false
                            }
                        }
                    }
                },
                enabled = state.currentIndex in state.queue.indices,
            ) {
                Icon(Icons.Filled.MyLocation, contentDescription = "定位当前")
            }
            TextButton(
                onClick = { showClearConfirm = true },
                enabled = state.queue.size > 1,
            ) {
                Text("清空")
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { onIntent(QueueIntent.CyclePlayMode) }) {
                Icon(
                    imageVector = state.playMode.icon(),
                    contentDescription = state.playMode.label,
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = state.playMode.label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        HorizontalDivider()

        state.hasQueue.takeUnless { it }?.let {
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text("队列为空", style = MaterialTheme.typography.bodyMedium)
            }
            return@Column
        }

        LazyColumn(modifier = Modifier.fillMaxSize(), state = listState) {
            itemsIndexed(
                state.queue,
                key = { index, _ -> itemKeys[index] },
            ) { index, song ->
                val isCurrent = index == state.currentIndex
                val isDragging = index == draggingIndex
                QueueRow(
                    song = song,
                    index = index,
                    isCurrent = isCurrent,
                    isPlaying = state.isPlaying,
                    playWhenReady = state.playWhenReady,
                    isBuffering = state.isBuffering,
                    isDragging = isDragging,
                    dragOffsetY = dragOffsetY * isDragging.compareTo(false),
                    modifier = Modifier
                        .animateItem()
                        .onSizeChanged { size ->
                            size.height.takeIf { it > 0 }?.let {
                                itemHeightPx = it.toFloat()
                            }
                        },
                    onClick = { onIntent(QueueIntent.SongClicked(index)) },
                    onRemove = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onIntent(QueueIntent.Remove(index))
                    },
                    onDragStart = {
                        draggingIndex = index
                        dragOffsetY = 0f
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    },
                    onDrag = { dragAmount ->
                        (draggingIndex < 0 || itemHeightPx <= 0f)
                            .takeIf { it }?.let { return@QueueRow }
                        dragOffsetY += dragAmount
                        val steps = (dragOffsetY / itemHeightPx).roundToInt()
                        steps.takeIf { it != 0 }?.let { stepCount ->
                            val from = draggingIndex
                            val to = (from + stepCount)
                                .coerceIn(0, currentState.queue.lastIndex)
                            to.takeIf { it != from }?.also {
                                currentOnIntent(QueueIntent.Move(from, to))
                                draggingIndex = to
                                // 位移回收一个行高，视觉上手指与行不脱节
                                dragOffsetY -= (to - from) * itemHeightPx
                                haptic.performHapticFeedback(
                                    HapticFeedbackType.TextHandleMove,
                                )
                            } ?: run {
                                dragOffsetY = dragOffsetY.coerceIn(
                                    -itemHeightPx / 2f,
                                    itemHeightPx / 2f,
                                )
                            }
                        }
                    },
                    onDragEnd = {
                        draggingIndex = -1
                        dragOffsetY = 0f
                    },
                )
                HorizontalDivider()
            }
        }
    }

    showClearConfirm.takeIf { it }?.let { _ ->
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清空队列？") },
            text = { Text("只保留当前播放的这一首，其余全部移除。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        onIntent(QueueIntent.ClearQueue)
                    },
                ) { Text("清空") }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun QueueRow(
    song: Song,
    index: Int,
    isCurrent: Boolean,
    isPlaying: Boolean,
    playWhenReady: Boolean,
    isBuffering: Boolean,
    isDragging: Boolean,
    dragOffsetY: Float,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onRemove: () -> Unit,
    onDragStart: () -> Unit,
    onDrag: (Float) -> Unit,
    onDragEnd: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val swipeOffsetX = remember { Animatable(0f) }
    val currentOnRemove by rememberUpdatedState(onRemove)
    val currentOnDrag by rememberUpdatedState(onDrag)
    val currentOnDragStart by rememberUpdatedState(onDragStart)
    val currentOnDragEnd by rememberUpdatedState(onDragEnd)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .then(listOf(Modifier, Modifier.zIndex(1f))[isDragging.compareTo(false)]),
    ) {
        // 左滑删除的红色底（露出多少由滑动进度决定）
        val reveal = with(density) { (-swipeOffsetX.value / 96.dp.toPx()).coerceIn(0f, 1f) }
        (reveal > 0f).takeIf { it }?.let { _ ->
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = reveal),
                    )
                    .padding(end = 20.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    translationX = swipeOffsetX.value
                    translationY = dragOffsetY
                    shadowElevation = 12.dp.toPx() * isDragging.compareTo(false)
                }
                .background(
                    listOf(
                        MaterialTheme.colorScheme.surface,
                        MaterialTheme.colorScheme.surfaceVariant,
                    )[isDragging.compareTo(false)],
                )
                .pointerInput(Unit) {
                    val threshold = 96.dp.toPx()
                    val flingVelocity = 800.dp.toPx()
                    var totalX = 0f
                    var thresholdFired = false
                    val tracker = VelocityTracker()
                    detectHorizontalDragGestures(
                        onDragStart = { start ->
                            totalX = 0f
                            thresholdFired = false
                            tracker.resetTracking()
                            tracker.addPosition(0L, start)
                        },
                        onDragEnd = {
                            val velocity = tracker.calculateVelocity()
                            val shouldRemove = swipeOffsetX.value < -threshold ||
                                (velocity.x < -flingVelocity &&
                                    swipeOffsetX.value < -32.dp.toPx())
                            shouldRemove.takeIf { it }?.let {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                currentOnRemove()
                            } ?: scope.launch {
                                swipeOffsetX.animateTo(0f, spring())
                            }
                        },
                        onDragCancel = {
                            scope.launch { swipeOffsetX.animateTo(0f, spring()) }
                        },
                    ) { change, dragAmount ->
                        tracker.addPosition(change.uptimeMillis, change.position)
                        // 只认左滑删除；右滑不跟手
                        totalX = (totalX + dragAmount).coerceAtMost(0f)
                        val capped = totalX.coerceAtLeast(-160.dp.toPx())
                        scope.launch { swipeOffsetX.snapTo(capped) }
                        (!thresholdFired && capped < -threshold)
                            .takeIf { it }?.let {
                            thresholdFired = true
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        change.consume()
                    }
                }
                .clickable(onClick = onClick)
                .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(24.dp), Alignment.Center) {
                isCurrent.takeIf { it }?.let { _ ->
                    when {
                        // 缓冲中显示 spinner，不拿 PlayArrow 冒充
                        isBuffering -> BufferingSpinner(
                            color = MaterialTheme.colorScheme.primary,
                            size = 18.dp,
                        )
                        isPlaying -> Icon(
                            imageVector = Icons.Filled.Pause,
                            contentDescription = "正在播放",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        else -> Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = listOf("已暂停", "缓冲中")
                                [playWhenReady.compareTo(false)],
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                } ?: run {
                    Text(
                        text = "${index + 1}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.width(8.dp))

            CoverImage(
                model = song.coverUrl,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
                shape = YieYuShapes.small,
            )

            Spacer(Modifier.width(12.dp))

            Column(Modifier.weight(1f)) {
                Text(
                    text = song.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = listOf(
                        MaterialTheme.colorScheme.onSurface,
                        MaterialTheme.colorScheme.primary,
                    )[isCurrent.compareTo(false)],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = song.artist,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            IconButton(onClick = onRemove) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "从队列移除",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            // 拖拽手柄：按住上下拖排序（与左滑删除方向正交，不抢手势）
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .pointerInput(Unit) {
                        detectVerticalDragGestures(
                            onDragStart = { currentOnDragStart() },
                            onDragEnd = { currentOnDragEnd() },
                            onDragCancel = { currentOnDragEnd() },
                        ) { change, dragAmount ->
                            currentOnDrag(dragAmount)
                            change.consume()
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.DragHandle,
                    contentDescription = "拖动排序",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

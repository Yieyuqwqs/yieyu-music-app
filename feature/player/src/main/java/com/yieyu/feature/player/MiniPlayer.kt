package com.yieyu.feature.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.util.LyricTiming
import com.yieyu.core.player.NowPlayingLyric
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.domain.model.lyricEffects
import com.yieyu.core.ui.LyricWordUi
import com.yieyu.core.ui.lyricWordColors
import com.yieyu.core.ui.rememberCoverColor
import com.yieyu.core.ui.rememberLyricFontFamily
import com.yieyu.core.ui.wordedText
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** 全局底部迷你播放条：圆形封面 + 歌名-歌手 + 当前歌词行 + 底部细进度线；横滑切歌、上滑展开 */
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
            lyricSnapshotFlow = viewModel.lyricSnapshot,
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
    lyricSnapshotFlow: StateFlow<NowPlayingLyric>,
    coverColor: Color,
    onIntent: (MiniPlayerIntent) -> Unit,
    onOpen: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    // 拖动偏移用普通 float state 同步写：旧实现每帧 move 都
    // scope.launch { animatable.snapTo(...) }，协程排队到主线程
    // 下一轮才生效，快速拖动时位移滞后手指一拍、队列里还堆
    // 一串过时 snapTo。现在 move 事件里直接写 state（graphicsLayer
    // 读，layer 阶段生效），松手回弹才走 animate() 协程写同一 state。
    val offsetX = remember { mutableFloatStateOf(0f) }
    val offsetY = remember { mutableFloatStateOf(0f) }
    // 回弹动画句柄：新拖动开始先取消，避免回弹与手指抢位移
    val settleJobs = remember {
        object {
            var x: Job? = null
            var y: Job? = null
        }
    }
    // 手势回调读最新状态，pointerInput 不因状态变化重启（重启会掐断进行中的拖动）
    val currentState by rememberUpdatedState(state)
    val currentOnOpen by rememberUpdatedState(onOpen)
    val currentOnIntent by rememberUpdatedState(onIntent)
    val density = LocalDensity.current
    // 单一播放时钟（与播放页同一实现）：进度线与当前歌词行共用这一份 State，
    // 本体不读 .value 不逐帧重组，只有两个叶子读。不要给歌词行再建一个时钟，
    // 两份外推参数/校准时机不同必然错位（播放页三时钟滞后就是这么来的）。
    val songKey = state.song?.let { "${it.source.name}|${it.id}" }
    val smoothPosition = rememberSmoothPositionState(
        positionFlow = positionFlow,
        isPlaying = state.isPlaying,
        speed = state.speed,
        resetKey = songKey,
    )
    // 圆封面黑胶旋转（与播放页大圆同一实现）：跟播放意图转/停，
    // 角度只在下面 graphicsLayer 里读，逐帧不重组整条迷你条；
    // 切歌不重置，盘面连续转过换图瞬间。
    val coverRotation = rememberCoverRotation(state.playWhenReady)

    // 真透明条：不走 GlassSurface——模糊采样本身就是一层与背景
    // 不一致的毛玻璃色块（饱和度还被抬高），描边又勾出框，
    // tint 再透明也读作「有底」。这里只 clip 限住点按波纹范围，
    // 不画任何底/模糊/描边/高光/阴影，只剩封面、文字与控件；
    // 文字走 onGlass 实色（对比度已按背景明暗修正，背景自带
    // scrim 下限），封面色只用在进度条上点缀。
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(24.dp))
            .graphicsLayer {
                translationX = offsetX.floatValue
                translationY = offsetY.floatValue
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
                        // 上一次回弹还没结束就又按下：先停回弹，位移归手指
                        settleJobs.x?.cancel()
                        settleJobs.y?.cancel()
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
                                val goNext = offsetX.floatValue < -swipeThreshold ||
                                    (velocity.x < -flingVelocity && offsetX.floatValue < -24.dp.toPx())
                                val goPrevious = offsetX.floatValue > swipeThreshold ||
                                    (velocity.x > flingVelocity && offsetX.floatValue > 24.dp.toPx())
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
                                val shouldOpen = offsetY.floatValue < -openThreshold ||
                                    (velocity.y < -flingVelocity && offsetY.floatValue < -20.dp.toPx())
                                if (shouldOpen) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    currentOnOpen()
                                }
                            }
                        }
                        settleJobs.x = scope.launch {
                            animate(
                                initialValue = offsetX.floatValue,
                                targetValue = 0f,
                                animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                            ) { value, _ -> offsetX.floatValue = value }
                        }
                        settleJobs.y = scope.launch {
                            animate(
                                initialValue = offsetY.floatValue,
                                targetValue = 0f,
                                animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                            ) { value, _ -> offsetY.floatValue = value }
                        }
                    },
                    onDragCancel = {
                        settleJobs.x = scope.launch {
                            animate(offsetX.floatValue, 0f, animationSpec = spring()) { value, _ ->
                                offsetX.floatValue = value
                            }
                        }
                        settleJobs.y = scope.launch {
                            animate(offsetY.floatValue, 0f, animationSpec = spring()) { value, _ ->
                                offsetY.floatValue = value
                            }
                        }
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
                            offsetX.floatValue = capped
                            if (!thresholdFired && abs(capped) >= swipeThreshold) {
                                thresholdFired = true
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                        2 -> {
                            // 只认上滑展开；下滑不跟手（底部条下滑无语义）
                            val damped = (totalY.coerceAtMost(0f) * 0.6f)
                                .coerceAtLeast(-72.dp.toPx())
                            offsetY.floatValue = damped
                            if (!thresholdFired && damped <= -openThreshold * 0.6f) {
                                thresholdFired = true
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                    }
                    change.consume()
                }
            },
    ) {
        Column {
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
                    modifier = Modifier
                        .size(42.dp)
                        .graphicsLayer { rotationZ = coverRotation.floatValue },
                    shape = CircleShape,
                )
                Spacer(Modifier.width(10.dp))
                // 双行固定槽高（随字号缩放、与歌词有无/开关无关）：
                // 歌词行出现/消失/切歌手名都只换字不换高，底栏实测高恒定，
                // 不破坏 overlay + 恒定预留高度的返回防抖结构。
                Column(Modifier.weight(1f)) {
                    Box(
                        modifier = Modifier.height(with(density) { 20.sp.toDp() }),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        MarqueeText(
                            text = remember(
                                state.song?.title,
                                state.song?.artist,
                                state.song?.source,
                                state.actualSource,
                            ) {
                                val title = state.song?.title.orEmpty()
                                val artist = state.song?.artist.orEmpty()
                                val base = if (artist.isBlank()) title else "$title - $artist"
                                // 已换源时标题行带实际来源，不冒充原平台
                                val switched = state.actualSource
                                    ?.takeIf { it != state.song?.source }
                                if (switched == null) base else "$base · ${switched.label}"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.onGlass,
                        )
                    }
                    MiniLyricLeaf(
                        lyricSnapshotFlow = lyricSnapshotFlow,
                        songKey = songKey,
                        artist = state.song?.artist.orEmpty(),
                        positionState = smoothPosition,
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
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { onIntent(MiniPlayerIntent.Retry) }) {
                        Text("重试")
                    }
                }
            }
            // 细进度线贴底（对齐参考截图）；高度恒定 2dp，与歌词行无关
            MiniProgressLeaf(
                positionState = smoothPosition,
                durationMs = state.durationMs,
                color = coverColor,
                trackColor = tokens.onGlass.copy(alpha = 0.22f),
            )
        }
    }
}

/**
 * 进度线叶子：读 MiniPlayer 层共用的单一时钟。
 * 时钟读数放在 progress lambda 里（Material3 在绘制阶段调用它），
 * 逐帧只重绘这一条线、不重组叶子；旧实现先在组合阶段读 .value
 * 再把结果塞进 lambda，等于每帧重组一次，白绕一圈。
 */
@Composable
private fun MiniProgressLeaf(
    positionState: State<Long>,
    durationMs: Long,
    color: Color,
    trackColor: Color,
) {
    LinearProgressIndicator(
        progress = {
            if (durationMs > 0L) {
                (positionState.value.toFloat() / durationMs).coerceIn(0f, 1f)
            } else {
                0f
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .height(2.dp)
            .padding(horizontal = 22.dp),
        color = color,
        trackColor = trackColor,
    )
}

/**
 * 当前歌词行叶子：标题下方小字，实时跟随 MiniPlayer 共用的单一时钟。
 *
 * - 数据读共享 [NowPlayingLyric] 快照（播放页/桌面歌词同一份，不重复拉接口）；
 *   快照歌曲与当前曲对不上（切歌瞬间）、加载中、失败、无歌词、开关关、
 *   前奏/间奏/尾奏时一律回退歌手名——槽位恒高只换字，不留空不闪烁不改高。
 * - 性能：当前行用 derivedStateOf 读时钟，只在换行时重组本叶子；
 *   逐字高亮把时钟量化到 [WORD_HIGHLIGHT_BUCKET_MS] 一档再上色，
 *   不逐帧重组，更不驱动整条 MiniPlayer。无逐字时间轴时整行显示。
 * - 字体跟随歌词字体设置（跟随全局/单独选款与沉浸歌词同口径）。
 */
@Composable
private fun MiniLyricLeaf(
    lyricSnapshotFlow: StateFlow<NowPlayingLyric>,
    songKey: String?,
    artist: String,
    positionState: State<Long>,
) {
    val tokens = LocalYieYuTokens.current
    val settings = tokens.settings
    val density = LocalDensity.current
    val snapshot by lyricSnapshotFlow.collectAsStateWithLifecycle()
    val lines = remember(snapshot, songKey, settings.miniPlayerLyricEnabled) {
        if (
            settings.miniPlayerLyricEnabled &&
            songKey != null &&
            snapshot.songKey == songKey &&
            !snapshot.loading &&
            !snapshot.failed
        ) {
            snapshot.lyric.lines.sortedBy { it.timeMs }
        } else {
            emptyList()
        }
    }
    // 换行才重组：derivedStateOf 每帧二分查找，结果相等不通知
    val currentLine by remember(lines) {
        derivedStateOf { selectMiniLyricLine(lines, positionState.value) }
    }
    // 逐字上色节流：时钟量化成档，叶子最多约 16fps 重组且只重组这一行字
    val highlightBucket by remember(positionState) {
        derivedStateOf { positionState.value / WORD_HIGHLIGHT_BUCKET_MS }
    }
    val style = MaterialTheme.typography.labelSmall.copy(
        fontSize = 12.sp,
        lineHeight = 17.sp,
        fontFamily = rememberLyricFontFamily(settings),
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(with(density) { 18.sp.toDp() })
            // 歌词逐行变化不进无障碍朗读（标题已含歌名-歌手），防 TalkBack 刷屏
            .clearAndSetSemantics {},
        contentAlignment = Alignment.CenterStart,
    ) {
        // 动效只读 LyricEffects：羽化与用户选色与沉浸/歌词窗同口径，
        // 此前迷你条写死 onGlass 两色且无羽化，选色在底栏不生效
        val effects = settings.lyricEffects()
        val wordColors = effects.lyricWordColors(
            accent = tokens.onGlass,
            onBackground = tokens.onGlassVariant,
            unsungDimAlpha = 0.55f,
        )
        val line = currentLine
        val words = line?.words?.takeIf { ws ->
            effects.animationEnabled && ws.any { it.text.isNotBlank() }
        }
        when {
            line == null -> Text(
                text = artist,
                style = style,
                color = tokens.onGlassVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            words != null -> Text(
                text = remember(line, highlightBucket, wordColors, effects.featherFraction) {
                    wordedText(
                        words = words.map { LyricWordUi(it.text, it.startMs, it.durationMs) },
                        positionMs = highlightBucket * WORD_HIGHLIGHT_BUCKET_MS,
                        active = wordColors.sung,
                        dim = wordColors.unsung,
                        featherWidthFraction = effects.featherFraction,
                    )
                },
                style = style,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            else -> Text(
                text = line.text,
                style = style,
                color = tokens.onGlassVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private const val WORD_HIGHLIGHT_BUCKET_MS = 60L

/**
 * 迷你条当前行判定（纯函数，可单测）。[lines] 须按 timeMs 升序。
 *
 * 返回 null = 显示歌手名：前奏（首行未到，不提前显示）、当前行是空行
 * （LRC 常用空行标间奏起点）、间奏、尾奏（末行唱完超过间奏阈值）。
 * 间奏口径与沉浸歌词一致（[LyricTiming.isInterlude]）：有逐字时间轴时
 * 按末字结束判；只有行级时间时不猜唱完时刻，长间隔保持当前行，
 * 与播放页/车载歌词同一行为，不自创一套。
 */
internal fun selectMiniLyricLine(lines: List<LyricLine>, positionMs: Long): LyricLine? {
    // 二分找最后一行 timeMs <= positionMs（时钟逐帧调用，不线性扫全表）
    var lo = 0
    var hi = lines.size - 1
    var index = -1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (lines[mid].timeMs <= positionMs) {
            index = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    if (index < 0) return null
    val current = lines[index]
    if (current.text.isBlank()) return null
    val next = lines.getOrNull(index + 1)
    val currentEndMs = current.words.lastOrNull()?.let { last ->
        LyricTiming.wordEndMs(last.startMs, last.durationMs, null)
    }
    if (next != null) {
        val interlude = LyricTiming.isInterlude(
            positionMs = positionMs,
            currentLineEndMs = currentEndMs ?: next.timeMs,
            nextLineStartMs = next.timeMs,
        )
        if (interlude) return null
    } else if (
        currentEndMs != null &&
        positionMs > currentEndMs + LyricTiming.INTERLUDE_THRESHOLD_MS
    ) {
        return null
    }
    return current
}

package com.yieyu.feature.player

import androidx.activity.compose.BackHandler
import android.util.Log
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.CoverStyle
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SpectrumStyle
import com.yieyu.core.domain.util.LogRedactor
import com.yieyu.core.ui.FluidBackground
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import com.yieyu.feature.player.sections.CoverBottomControls
import com.yieyu.feature.player.sections.CoverModeContent
import com.yieyu.feature.player.sections.CoverTopBar
import com.yieyu.feature.player.sections.ImmersiveLyricsLeaf
import com.yieyu.feature.player.sections.LyricsBottomControls
import com.yieyu.feature.player.sections.LyricsTopBar
import com.yieyu.feature.player.sections.MoreSection
import com.yieyu.feature.player.sections.PAGER_FLIP_FRACTION
import com.yieyu.feature.player.sections.PagerDirection
import com.yieyu.feature.player.sections.PagerPageLayer
import com.yieyu.feature.player.sections.PagerSide
import com.yieyu.feature.player.sections.PlayerOverlayState
import com.yieyu.feature.player.sections.PlayerOverlays
import com.yieyu.feature.player.sections.SpectrumLeaf
import com.yieyu.feature.player.sections.pagerDirectionLock
import com.yieyu.feature.player.sections.pagerFlipTargetOffset
import com.yieyu.feature.player.sections.pagerRubberOffset
import com.yieyu.feature.player.sections.pagerShouldFlip
import com.yieyu.feature.player.sections.shareSong

@Composable
fun PlayerScreen(
    state: PlayerUiState,
    spectrumFlow: StateFlow<FloatArray>,
    positionFlow: StateFlow<Long>,
    waveformFlow: StateFlow<com.yieyu.core.player.WaveformState> =
        kotlinx.coroutines.flow.MutableStateFlow(
            com.yieyu.core.player.WaveformState.EMPTY,
        ),
    onIntent: (PlayerIntent) -> Unit,
    onBack: () -> Unit,
    onOpenQueue: () -> Unit,
    coverColor: Color,
    modifier: Modifier = Modifier,
    coverStyle: CoverStyle = CoverStyle.LARGE,
    spectrumStyle: SpectrumStyle = SpectrumStyle.BARS,
    beatPulseFlow: StateFlow<Float> =
        kotlinx.coroutines.flow.MutableStateFlow(0f),
    beatPulseEnabled: Boolean = true,
    onCoverStyleChange: (CoverStyle) -> Unit = {},
    onSpectrumStyleChange: (SpectrumStyle) -> Unit = {},
    lyricAnimationEnabled: Boolean = true,
    onLyricAnimationChange: (Boolean) -> Unit = {},
    onOpenArtist: (Song) -> Unit = {},
    onOpenAlbum: (Song) -> Unit = {},
    onOpenLyricSettings: () -> Unit = {},
    /** 「更多 > 歌曲 > 换源」拉跨平台同曲候选；null 不给入口 */
    onLoadCrossSource: (suspend (Song) -> List<com.yieyu.core.domain.util.CrossSourceCandidate>)? = null,
    /** EQ 预设文件导入：存下并返回实际条数 */
    onImportEqCurves: (List<com.yieyu.core.domain.model.EqCurve>) -> Int = { 0 },
) {
    val context = LocalContext.current
    // 纯歌词形态 = 默认进沉浸歌词；临时点封面/歌词钮切换不改偏好，
    // 只有形态本身变化（设置页/播放页切换钮）才重置到形态默认面
    var showLyrics by rememberSaveable {
        mutableStateOf(coverStyle == CoverStyle.LYRICS_ONLY)
    }
    // coverStyle 变化重置到形态默认面走下方 resetPagerTo（单一
    // 分页状态入口），不在这里裸写 showLyrics 绕过落位动画状态
    var showSpectrum by rememberSaveable { mutableStateOf(true) }
    val overlays = remember { PlayerOverlayState() }
    // 歌词模式控制区：默认显示、3 秒无操作自动隐藏、点按唤回（overlay 不挤歌词）
    var controlsVisible by remember { mutableStateOf(true) }
    var lastWakeMs by remember { mutableLongStateOf(0L) }
    fun wakeControls() {
        controlsVisible = true
        lastWakeMs = System.currentTimeMillis()
    }
    LaunchedEffect(showLyrics) {
        showLyrics.takeIf { it }?.let { wakeControls() }
    }
    LaunchedEffect(showLyrics, controlsVisible, lastWakeMs) {
        (showLyrics && controlsVisible).takeIf { it }?.let {
            delay(3_000)
            controlsVisible = false
        }
    }
    // 播放错误原文只进内部日志且先脱敏（直链/卡密/cookie 不落 logcat），界面只显示人话表文案
    LaunchedEffect(state.error) {
        state.error?.let { raw ->
            runCatching {
                Log.w(
                    LogRedactor.PLAYBACK_LOG_TAG,
                    LogRedactor.redact("player error shown: $raw"),
                )
            }
        }
    }
    // 出错/歌词失败时唤回控制区，错误行不能藏在隐藏层里
    LaunchedEffect(state.error, state.lyricFailed) {
        (state.error != null || state.lyricFailed).takeIf { it }
            ?.let { wakeControls() }
    }
    val currentWake by rememberUpdatedState { wakeControls() }

    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    // 下拉返回位移：Animatable 驱动 graphicsLayer，不重组整页
    val offsetY = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        // 重新进入播放页时位移归零（下拉退出动画的残留不能带回来）
        offsetY.snapTo(0f)
    }
    val dismissDistancePx = with(density) { 320.dp.toPx() }
    // 封面↔歌词横滑分页位移（相对当前 settled 页，px）：拖动中同步写 MutableFloatState、
    // 只失效 graphicsLayer，不重组整页；落位弹簧用 animate() 驱动同一状态。
    val pageOffsetState = remember { mutableFloatStateOf(0f) }
    val pageTransitioningState = remember { mutableStateOf(false) }
    val pageWidthPxState = remember { mutableIntStateOf(0) }
    // 0.618 软锚点布局：内容区实测尺寸（扣系统栏后）喂纯函数分配，
    // 尺寸变化（旋转/折叠）才重算，逐帧不参与
    val contentSizeState = remember {
        mutableStateOf(androidx.compose.ui.unit.IntSize.Zero)
    }
    val layout = remember(contentSizeState.value, density) {
        playerLayoutMetrics(
            widthDp = contentSizeState.value.width / density.density,
            heightDp = contentSizeState.value.height / density.density,
        )
    }
    val pageSettleJobState = remember { mutableStateOf<Job?>(null) }
    val currentShowLyrics by rememberUpdatedState(showLyrics)
    val currentSetShowLyrics by rememberUpdatedState<(Boolean) -> Unit> { showLyrics = it }
    // 松手落位：过阈值/甩动翻页，否则弹簧回位；初速继承手指速度。
    // 翻页与位移归零、transitioning 关闭三写之间无挂起，同一帧生效不闪空。
    fun settlePage(velocityX: Float) {
        val width = pageWidthPxState.intValue.toFloat()
        val offset = pageOffsetState.floatValue
        (width <= 0f || offset == 0f).takeIf { it }?.let {
            pageOffsetState.floatValue = 0f
            pageTransitioningState.value = false
            return
        }
        val lyrics = currentShowLyrics
        val flip = pagerShouldFlip(
            offset = offset,
            velocityX = velocityX,
            widthPx = width,
            showLyrics = lyrics,
            flingVelocityPx = with(density) { 700.dp.toPx() },
            minFlingOffsetPx = with(density) { 24.dp.toPx() },
        )
        val target = width * listOf(-1f, 1f)[lyrics.compareTo(false)] *
            flip.compareTo(false)
        pageSettleJobState.value?.cancel()
        pageSettleJobState.value = scope.launch {
            animate(
                initialValue = offset,
                targetValue = target,
                initialVelocity = velocityX,
                // 临界阻尼是渐近逼近：刚度太低时最后几 px 爬行近半秒、边角一直露一点没直接过去。刚度提到 Medium 且
                // 1px 内即结束，随后翻页+归零同帧吸附精确落位。
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium,
                    visibilityThreshold = 1f,
                ),
            ) { value, _ -> pageOffsetState.floatValue = value }
            flip.takeIf { it }?.let { currentSetShowLyrics(!lyrics) }
            pageOffsetState.floatValue = 0f
            pageTransitioningState.value = false
        }
    }
    // 外部直达切面（形态变化/更多菜单开关）的唯一入口：取消在飞的落位动画并把位移/transitioning 一
    // 并归零。
    fun resetPagerTo(lyrics: Boolean) {
        pageSettleJobState.value?.cancel()
        pageSettleJobState.value = null
        pageOffsetState.floatValue = 0f
        pageTransitioningState.value = false
        currentSetShowLyrics(lyrics)
    }
    LaunchedEffect(coverStyle) {
        resetPagerTo(coverStyle == CoverStyle.LYRICS_ONLY)
    }
    // 点封面/回封面走与横滑同一套分页落位动画，不布尔直翻硬跳全屏。目标位移由 pagerFlipTargetOffset 给：
    // 动画进行中请求回当前面时目标为 0，动画回位而不是同页早退被在飞动画覆盖。
    fun flipToPage(lyrics: Boolean) {
        val width = pageWidthPxState.intValue.toFloat()
        val target = pagerFlipTargetOffset(lyrics, currentShowLyrics, width)
        when {
            width <= 0f -> resetPagerTo(lyrics)
            pageOffsetState.floatValue == target &&
                !pageTransitioningState.value -> currentSetShowLyrics(lyrics)
            else -> {
                pageTransitioningState.value = true
                pageSettleJobState.value?.cancel()
                pageSettleJobState.value = scope.launch {
                    animate(
                        initialValue = pageOffsetState.floatValue,
                        targetValue = target,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMedium,
                            visibilityThreshold = 1f,
                        ),
                    ) { value, _ -> pageOffsetState.floatValue = value }
                    currentSetShowLyrics(lyrics)
                    pageOffsetState.floatValue = 0f
                    pageTransitioningState.value = false
                }
            }
        }
    }
    // 系统返回先退歌词层回封面，不直接弹播放页回主页
    BackHandler(enabled = showLyrics) { flipToPage(lyrics = false) }
    LaunchedEffect(Unit) {
        // 重新进入播放页时分页位移归零，不带回上次半路状态
        pageOffsetState.floatValue = 0f
        pageTransitioningState.value = false
    }
    // 单一播放时钟：进度条/歌词高亮/逐字上色共用，帧级外推+tick校准
    val songKey = state.song?.let { "${it.source.name}|${it.id}" }
    val smoothPosition = rememberSmoothPositionState(
        positionFlow = positionFlow,
        isPlaying = state.isPlaying,
        speed = state.speed,
        resetKey = songKey,
    )
    // 叶子切片：常驻子组件只吃各自用到的字段（见 CoverTopBar 等签名），
    // 响度/和弦/定时等高频字段变化时整页 state 换新实例，字段没变的叶子靠强跳过直接跳过，不跟着重组。
    val currentSong = state.song
    val currentState by rememberUpdatedState(state)
    val currentOnIntent by rememberUpdatedState(onIntent)
    val currentOnBack by rememberUpdatedState(onBack)

    FluidBackground(
        coverColor = coverColor,
        isPlaying = state.isPlaying,
        coverUrl = state.song?.coverUrl,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                // 歌词模式点按唤回控制区：只在 Initial 通道观察、不消费事件，
                // 点行 seek / 歌词滚动 / 按钮都不受影响；拖动（位移超 slop）不算点按
                .pointerInput(showLyrics) {
                    showLyrics.takeIf { it } ?: return@pointerInput
                    awaitPointerEventScope {
                        while (true) {
                            val downEvent = awaitPointerEvent(PointerEventPass.Initial)
                            val down = downEvent.changes
                                .firstOrNull { it.changedToDown() } ?: continue
                            val startPos = down.position
                            val startTime = down.uptimeMillis
                            var moved = false
                            var pressed = true
                            while (pressed) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val change = event.changes
                                    .firstOrNull { it.id == down.id } ?: break
                                ((change.position - startPos).getDistance() >
                                    viewConfiguration.touchSlop)
                                    .takeIf { it }?.let { moved = true }
                                pressed = change.pressed
                                pressed.takeUnless { it }?.let {
                                    (!moved &&
                                        change.uptimeMillis - startTime < 500L)
                                        .takeIf { tap -> tap }
                                        ?.let { currentWake() }
                                }
                            }
                        }
                    }
                },
        ) {
            Column(
                modifier = modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .onSizeChanged { contentSizeState.value = it }
                    .graphicsLayer {
                        translationY = offsetY.value
                        // alpha 分母 dp 化：不同密度下淡出节奏一致
                        alpha = (1f - offsetY.value / dismissDistancePx)
                            .coerceIn(0.3f, 1f)
                    }
                    .padding(horizontal = 16.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .onSizeChanged { pageWidthPxState.intValue = it.width }
                        // 横滑分页：封面页左滑进歌词、歌词页右滑回封面，内容 1:1 跟手（锁定后位移=手指位移-锁定阈值，无跳变）。
                        .pointerInput(Unit) {
                            val lockThreshold = maxOf(
                                10.dp.toPx(),
                                viewConfiguration.touchSlop * 0.6f,
                            )
                            awaitEachGesture {
                                val down = awaitFirstDown(
                                    pass = PointerEventPass.Initial,
                                )
                                // 落位动画中按下：打断弹簧，从当前位移接管
                                pageSettleJobState.value
                                    ?.takeIf { it.isActive }?.cancel()
                                val baseOffset = pageOffsetState.floatValue
                                val start = down.position
                                val tracker = VelocityTracker()
                                tracker.addPosition(down.uptimeMillis, start)
                                var locked = false
                                var vertical = false
                                var lockDx = 0f
                                var thresholdFired = false
                                var pressed = true
                                while (pressed) {
                                    val event = awaitPointerEvent(
                                        PointerEventPass.Initial,
                                    )
                                    val change = event.changes
                                        .firstOrNull { it.id == down.id } ?: break
                                    tracker.addPosition(
                                        change.uptimeMillis,
                                        change.position,
                                    )
                                    val dx = change.position.x - start.x
                                    val dy = change.position.y - start.y
                                    (!locked && !vertical).takeIf { it }?.let {
                                        // 横纵同距锁定（见 pagerDirectionLock）：
                                        // 纵向占优归歌词滚动/下拉收起整段让路
                                        when (pagerDirectionLock(dx, dy, lockThreshold)) {
                                            PagerDirection.VERTICAL -> vertical = true
                                            PagerDirection.HORIZONTAL -> {
                                                locked = true
                                                lockDx = lockThreshold *
                                                    listOf(-1f, 1f)[(dx > 0f).compareTo(false)]
                                                pageTransitioningState.value = true
                                            }
                                            PagerDirection.UNDECIDED -> Unit
                                        }
                                    }
                                    locked.takeIf { it }?.let {
                                        val width =
                                            pageWidthPxState.intValue.toFloat()
                                        val raw = baseOffset + (dx - lockDx)
                                        // 有效方向 1:1；越界（封面右滑/歌词
                                        // 左滑）橡皮筋阻尼，松手弹回
                                        val offset = width.takeIf { it > 0f }
                                            ?.let { pageWidth ->
                                                pagerRubberOffset(
                                                    raw,
                                                    listOf(-pageWidth, 0f)[
                                                        currentShowLyrics
                                                            .compareTo(false)
                                                    ],
                                                    listOf(0f, pageWidth)[
                                                        currentShowLyrics
                                                            .compareTo(false)
                                                    ],
                                                )
                                            } ?: raw
                                        pageOffsetState.floatValue = offset
                                        (!thresholdFired && width > 0f &&
                                            abs(offset) > width * PAGER_FLIP_FRACTION)
                                            .takeIf { crossed -> crossed }?.let {
                                                thresholdFired = true
                                                haptic.performHapticFeedback(
                                                    HapticFeedbackType.TextHandleMove,
                                                )
                                            }
                                        change.consume()
                                    }
                                    pressed = change.pressed
                                    pressed.takeUnless { it }?.let {
                                        locked.takeIf { drag -> drag }
                                            ?.let { change.consume() }
                                        // 无论是否锁定都收口落位：打断动画后点按/纵滑松手也要按当前位移落稳并关 transitioning，
                                        // 旧实现位移恰为 0 时不收口，双层永久同组合白耗性能
                                        settlePage(
                                            when {
                                                locked -> tracker.calculateVelocity().x
                                                else -> 0f
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        // 纵向下拖收起：歌词模式纵拖归歌词列表滚动，
                        // 本手势不启用，收起靠顶栏按钮，避免与滚动抢手势。
                        .pointerInput(showLyrics) {
                            showLyrics.takeUnless { it } ?: return@pointerInput
                            val dismissThreshold = 96.dp.toPx()
                            val flingVelocity = 800.dp.toPx()
                            var totalY = 0f
                            var thresholdFired = false
                            val tracker = VelocityTracker()
                            detectVerticalDragGestures(
                                onDragStart = { start ->
                                    totalY = 0f
                                    thresholdFired = false
                                    tracker.resetTracking()
                                    tracker.addPosition(0L, start)
                                },
                                onDragEnd = {
                                    val velocity = tracker.calculateVelocity()
                                    val shouldDismiss =
                                        offsetY.value > dismissThreshold ||
                                            (velocity.y > flingVelocity &&
                                                offsetY.value > 32.dp.toPx())
                                    shouldDismiss.takeIf { it }?.let {
                                        // 滑出后直接返回：导航转场已改纯淡出，
                                        // 不再叠加整页下滑（旧叠加会先跳回再滑出=抖）
                                        scope.launch {
                                            offsetY.animateTo(
                                                dismissDistancePx,
                                                tween(durationMillis = 180),
                                            )
                                            currentOnBack()
                                        }
                                    } ?: scope.launch {
                                        offsetY.animateTo(
                                            0f,
                                            spring(
                                                dampingRatio =
                                                    Spring.DampingRatioMediumBouncy,
                                                stiffness =
                                                    Spring.StiffnessMediumLow,
                                            ),
                                            initialVelocity = velocity.y,
                                        )
                                    }
                                },
                                onDragCancel = {
                                    scope.launch { offsetY.animateTo(0f, spring()) }
                                },
                            ) { change, dragAmount ->
                                // 横滑分页已锁定：对角拖动不许再叠加下拉位移
                                pageTransitioningState.value.takeIf { it }
                                    ?.let {
                                        change.consume()
                                        return@detectVerticalDragGestures
                                    }
                                tracker.addPosition(change.uptimeMillis, change.position)
                                totalY += dragAmount
                                // 只认下拉；超过阈值后橡皮筋阻尼
                                val raw = totalY.coerceAtLeast(0f)
                                val damped = raw -
                                    (raw - dismissThreshold)
                                        .coerceAtLeast(0f) * 0.5f
                                scope.launch { offsetY.snapTo(damped) }
                                (!thresholdFired && damped >= dismissThreshold)
                                    .takeIf { it }?.let {
                                    thresholdFired = true
                                    haptic.performHapticFeedback(
                                        HapticFeedbackType.TextHandleMove,
                                    )
                                }
                                change.consume()
                            }
                        },
                ) {
                    // 封面/歌词双层分页：settled 时只组合当前层（零额外成本），
                    // 横滑锁定后才组合另一层并肩滑入。位移只在 graphicsLayer 里读，拖动逐帧不重组；出层轻微缩小淡出、入层由 0.97 恢复，方向感明确。
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clipToBounds(),
                    ) {
                        if (!showLyrics || pageTransitioningState.value) {
                            PagerPageLayer(
                                side = PagerSide.COVER,
                                showLyrics = showLyrics,
                                pageOffset = pageOffsetState,
                                pageWidthPx = pageWidthPxState,
                            ) {
                                CoverTopBar(
                                    hasMedia = state.hasMedia,
                                    isQualitySwitching = state.isQualitySwitching,
                                    isBuffering = state.isBuffering,
                                    onBack = onBack,
                                    onInfo = { overlays.showInfo = true },
                                    onShare = {
                                        currentSong?.let { shareSong(context, it) }
                                    },
                                )
                                CoverModeContent(
                                    layout = layout,
                                    song = state.song,
                                    isPlaying = state.isPlaying,
                                    lyric = state.lyric,
                                    positionState = smoothPosition,
                                    spectrumFlow = spectrumFlow,
                                    spectrumStyle = spectrumStyle,
                                    beatPulseFlow = beatPulseFlow,
                                    beatPulseEnabled = beatPulseEnabled,
                                    showSpectrum = showSpectrum,
                                    coverColor = coverColor,
                                    vinylDecor = coverStyle == CoverStyle.VINYL,
                                    onIntent = onIntent,
                                    onOpenArtist = onOpenArtist,
                                    onOpenAlbum = onOpenAlbum,
                                    onCoverTap = { flipToPage(lyrics = true) },
                                    onSpectrumTap = { overlays.showFluidVisualizer = true },
                                    onCoverDoubleTap = {
                                        haptic.performHapticFeedback(
                                            HapticFeedbackType.LongPress,
                                        )
                                        onIntent(
                                            PlayerIntent.ToggleFavorite(currentSong),
                                        )
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                        if (showLyrics || pageTransitioningState.value) {
                            PagerPageLayer(
                                side = PagerSide.LYRICS,
                                showLyrics = showLyrics,
                                pageOffset = pageOffsetState,
                                pageWidthPx = pageWidthPxState,
                            ) {
                                LyricsTopBar(
                                    title = state.song?.title.orEmpty(),
                                    artist = state.song?.artist.orEmpty(),
                                    isQualitySwitching = state.isQualitySwitching,
                                    isBuffering = state.isBuffering,
                                    // 左上先回封面，不直接退出播放页回主页
                                    onBack = { flipToPage(lyrics = false) },
                                    onMore = { overlays.moreSection = MoreSection.ROOT },
                                )
                                ImmersiveLyricsLeaf(
                                    lyric = state.lyric,
                                    artist = state.song?.artist.orEmpty(),
                                    positionState = smoothPosition,
                                    // 点行 seek 同时唤回控制区（与点按唤回同一入口）
                                    onIntent = { intent ->
                                        wakeControls()
                                        onIntent(intent)
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                if (coverStyle == CoverStyle.LYRICS_ONLY) {
                                    // 纯歌词形态保留频谱（固定高度，开关不挤歌词列表）
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(56.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (showSpectrum) {
                                            SpectrumLeaf(
                                                spectrumFlow, spectrumStyle,
                                                beatPulseFlow = beatPulseFlow,
                                                beatPulseEnabled = beatPulseEnabled,
                                                onTap = { overlays.showFluidVisualizer = true },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 封面底部控制：横滑进歌词时随分页进度淡出，翻页后高度收缩动画让歌词区平滑长高（旧版瞬间消失+歌词区跳高）；
                // 右滑回封面时展开淡入。直接叠在背景上，无玻璃控制卡。
                CoverBottomControls(
                    layout = layout,
                    visible = !showLyrics,
                    showLyrics = showLyrics,
                    pageOffset = pageOffsetState,
                    pageWidthPx = pageWidthPxState,
                    state = state,
                    positionState = smoothPosition,
                    waveformFlow = waveformFlow,
                    onIntent = onIntent,
                    onOpenQueue = onOpenQueue,
                    onVolume = { overlays.showVolume = true },
                    onAddToPlaylist = { overlays.playlistTarget = currentSong },
                    onMore = { overlays.moreSection = MoreSection.ROOT },
                )
            }

            // 歌词模式底部控制：overlay 定位，显隐不改变歌词列表尺寸
            if (showLyrics) {
                LyricsBottomControls(
                    layout = layout,
                    visible = controlsVisible,
                    state = state,
                    positionState = smoothPosition,
                    waveformFlow = waveformFlow,
                    onIntent = onIntent,
                    onOpenQueue = onOpenQueue,
                    onWakeControls = { wakeControls() },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp)
                        // 抬到与封面页同高：翻页按钮不跳位、进拇指自然区
                        .padding(bottom = layout.lyricsControlsBottomGapDp.dp),
                )
            }
        }
    }

    // ---------- 面板与对话框（独立窗口，不占播放页布局） ----------
    PlayerOverlays(
        overlays = overlays,
        state = state,
        positionFlow = positionFlow,
        spectrumFlow = spectrumFlow,
        beatPulseFlow = beatPulseFlow,
        beatPulseEnabled = beatPulseEnabled,
        coverColor = coverColor,
        coverStyle = coverStyle,
        spectrumStyle = spectrumStyle,
        showLyrics = showLyrics,
        showSpectrum = showSpectrum,
        lyricAnimationEnabled = lyricAnimationEnabled,
        onIntent = onIntent,
        onOpenQueue = onOpenQueue,
        onOpenArtist = onOpenArtist,
        onOpenAlbum = onOpenAlbum,
        onOpenLyricSettings = onOpenLyricSettings,
        onCoverStyleChange = onCoverStyleChange,
        onSpectrumStyleChange = onSpectrumStyleChange,
        onShowLyricsChange = { resetPagerTo(it) },
        onShowSpectrumChange = { showSpectrum = it },
        onLyricAnimationChange = onLyricAnimationChange,
        onLoadCrossSource = onLoadCrossSource,
        onImportEqCurves = onImportEqCurves,
    )
}


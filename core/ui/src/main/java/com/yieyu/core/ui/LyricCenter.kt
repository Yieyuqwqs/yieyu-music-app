package com.yieyu.core.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import com.yieyu.core.domain.model.LyricCenterBasis
import com.yieyu.core.domain.model.LyricCenterReference
import com.yieyu.core.nativebridge.NativeLyricCenter
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 歌词锚点定位（借鉴坤音 / music-lyric-player 的每行 Animatable 法）。
 *
 * 旧实现滚 LazyColumn 再逐帧测偏差纠偏：visibleItemsInfo.offset
 * 以 contentPadding 为原点、视觉坐标要换算，坐标系错位一处当前行
 * 就系统性沉底，落点复查用同一套坐标还盖章通过——改多少轮都不对。
 *
 * 锚点法没有滚动坐标系：按每行实测高累加 tops[]，当前行中心
 * center = tops[active] + height/2，整列偏移 = 锚点 - center
 * （Math.rint 整像素防文字发虚）；每行一个 Animatable，目标
 * tops[i] + 偏移，换行时各行 animateTo 新目标，延迟按距当前行
 * 的距离递增（ripple，封顶 5 步），远行慢半拍一圈圈荡开。
 * 当前行落点由构造保证在锚点上，不需要复查、不攒残差。
 *
 * 手动浏览是叠加在锚点偏移之上的 browse 偏移：拖拽 1:1 跟手、
 * 松手惯性衰减、停稳 3 秒后 browse 动画回 0 且跟随行更新到
 * 最新当前行（无回位按钮）。浏览期间跟随行冻结，歌词不在手指
 * 底下自己动。
 *
 * 只组合锚点附近一个窗口的行（半径按视口/行高估算），窗口外
 * 行高用估算值，入窗实测后 tops 自动修正、目标随之平滑跟上。
 * 字体景深羽化在行级焦点层（LyricAnimation），背景不参与模糊。
 */

/**
 * 锚点位置（当前行目标中心）仍走 C++ 纯数学（lyric_center.h，
 * 经 [NativeLyricCenter]）；so 不可用时兜底公式同口径：
 * 默认屏幕正中心换算、偏移钳制。公式改动须两边同步。
 */
fun lyricDesiredCenterPx(
    basis: LyricCenterBasis,
    reference: LyricCenterReference,
    offsetPercent: Float,
    viewportPx: Float,
    rootHeightPx: Int,
    listTopInRootPx: Float,
): Float = when {
    NativeLyricCenter.isAvailable -> NativeLyricCenter.desiredCenterPx(
        basis, reference, offsetPercent, viewportPx, rootHeightPx, listTopInRootPx,
    )
    else -> {
        val referenceCenterPx = when (reference) {
            LyricCenterReference.APP_WINDOW -> when {
                rootHeightPx > 0 && viewportPx > 0f ->
                    (rootHeightPx / 2f - listTopInRootPx)
                        .coerceIn(0f, viewportPx)
                else -> viewportPx / 2f
            }
            LyricCenterReference.LYRIC_AREA -> viewportPx / 2f
        }
        val basisHeightPx = when {
            basis == LyricCenterBasis.SCREEN && rootHeightPx > 0 ->
                rootHeightPx.toFloat()
            else -> viewportPx
        }
        (referenceCenterPx +
            offsetPercent.coerceIn(-50f, 50f) / 100f * basisHeightPx)
            .coerceIn(0f, viewportPx)
    }
}

fun lyricWindowCenterPx(viewportPx: Float, offsetPercent: Float): Float = when {
    NativeLyricCenter.isAvailable ->
        NativeLyricCenter.windowCenterPx(viewportPx, offsetPercent)
    else -> (viewportPx / 2f +
        offsetPercent.coerceIn(-50f, 50f) / 100f * viewportPx)
        .coerceIn(0f, viewportPx)
}

/** 每行顶边累加：tops[i] = Σ(行高 + 行距)（i 之前全部行） */
fun lyricLineTopsPx(heightsPx: List<Float>, itemSpacingPx: Float): FloatArray {
    val tops = FloatArray(heightsPx.size)
    var acc = 0f
    heightsPx.forEachIndexed { index, height ->
        tops[index] = acc
        acc += height + itemSpacingPx
    }
    return tops
}

/**
 * 整列锚点偏移：锚点 - 当前行中心，rint 到整像素。
 * 每行目标 = tops[i] + 本偏移，当前行中心构造上恰在锚点。
 */
fun lyricAnchorOffsetPx(
    anchorPx: Float,
    activeTopPx: Float,
    activeHeightPx: Float,
): Float = Math.rint(
    (anchorPx - (activeTopPx + activeHeightPx / 2f)).toDouble(),
).toFloat()

/** ripple 延迟：距当前行越远越晚出发，封顶 5 步不拖沓 */
fun lyricRippleDelayMs(
    distance: Int,
    staggerDelayMs: Int,
    enabled: Boolean,
): Long = when {
    enabled -> minOf(abs(distance), RIPPLE_MAX_STEPS) *
        staggerDelayMs.coerceAtLeast(0).toLong()
    else -> 0L
}

/**
 * 锚点歌词列。槽位 0 是前奏呼吸点（[preludeContent]，高
 * [preludeHeightPx]），歌词行 i 在槽位 i+1；[activeIndex] 为
 * -1（前奏）时锚定前奏槽位，与旧 LazyColumn 口径一致。
 *
 * [lineContent] 的 manualScrolling = 手指/惯性浏览中（浏览清晰
 * 与模糊保持用），programmaticScrolling = 跟随动画进行中
 * （模糊半径直接落档用）。
 */
@Composable
fun LyricAnchorColumn(
    linesKey: Any?,
    lineCount: Int,
    activeIndex: Int,
    anchorPx: Float,
    viewportPx: Float,
    estimatedLinePx: Float,
    preludeHeightPx: Float,
    itemSpacingPx: Float,
    animationEnabled: Boolean,
    scrollDurationMs: Int,
    staggerEnabled: Boolean,
    staggerDelayMs: Int,
    modifier: Modifier = Modifier,
    onManualScrollingChanged: (Boolean) -> Unit = {},
    preludeContent: @Composable () -> Unit,
    lineContent: @Composable (
        index: Int,
        manualScrolling: Boolean,
        programmaticScrolling: Boolean,
    ) -> Unit,
) {
    val slotCount = lineCount + 1
    val activeSlot = (activeIndex + 1).coerceIn(0, slotCount - 1)
    val scope = rememberCoroutineScope()

    // 行高实测表：入窗行 onSizeChanged 回填，窗口外保持估算
    val heights = remember(linesKey, slotCount) {
        mutableStateListOf<Float>().apply {
            add(preludeHeightPx)
            repeat(lineCount) { add(estimatedLinePx) }
        }
    }
    val tops = lyricLineTopsPx(heights, itemSpacingPx)

    // 跟随行：浏览暂停期间冻结，停稳回位时才追上最新当前行
    var followSlot by remember(linesKey) { mutableIntStateOf(activeSlot) }
    var followPaused by remember(linesKey) { mutableStateOf(false) }
    var browsing by remember(linesKey) { mutableStateOf(false) }
    var programmatic by remember(linesKey) { mutableStateOf(false) }
    // 首帧落位先吸附：行高从估算修正到实测的几帧不许滑入
    var placed by remember(linesKey) { mutableStateOf(false) }
    val browse = remember(linesKey) { Animatable(0f) }
    var returnJob by remember(linesKey) { mutableStateOf<Job?>(null) }

    val safeFollow = followSlot.coerceIn(0, slotCount - 1)
    val anchorOffset = lyricAnchorOffsetPx(
        anchorPx, tops[safeFollow], heights[safeFollow],
    )
    // browse 边界：首/末槽位中心最多拖到锚点，不许整列拖飞
    val minBrowse = anchorPx -
        (tops[slotCount - 1] + heights[slotCount - 1] / 2f) - anchorOffset
    val maxBrowse = anchorPx -
        (tops[0] + heights[0] / 2f) - anchorOffset
    SideEffect { browse.updateBounds(minBrowse, maxBrowse) }

    val radius = (ceil(viewportPx / estimatedLinePx.coerceAtLeast(1f)).toInt() + 4)
        .coerceIn(8, 24)
    // 组合窗口中心：跟随时锚定跟随行，浏览时随 browse 偏移滑动
    var windowCenter by remember(linesKey) { mutableIntStateOf(safeFollow) }
    LaunchedEffect(linesKey) {
        snapshotFlow {
            followSlot - (browse.value / estimatedLinePx.coerceAtLeast(1f)).roundToInt()
        }.collect { center ->
            windowCenter = center.coerceIn(0, slotCount - 1)
        }
    }
    val centerSlot = when {
        followPaused -> windowCenter
        else -> safeFollow
    }
    val firstSlot = (centerSlot - radius).coerceAtLeast(0)
    val lastSlot = (centerSlot + radius).coerceAtMost(slotCount - 1)

    // 远距离 seek 直接吸附：整列飞掠半屏以上只会糊成一片
    val previousFollow = remember(linesKey) { mutableIntStateOf(safeFollow) }
    val farJump = abs(safeFollow - previousFollow.intValue) > radius
    SideEffect { previousFollow.intValue = safeFollow }
    val animateFollow = animationEnabled && placed && !farJump &&
        scrollDurationMs > 0

    LaunchedEffect(linesKey) {
        delay(PLACED_DELAY_MS)
        placed = true
    }
    LaunchedEffect(activeSlot, followPaused) {
        when {
            !followPaused -> followSlot = activeSlot
            else -> Unit
        }
    }
    LaunchedEffect(browsing) { onManualScrollingChanged(browsing) }
    LaunchedEffect(safeFollow, animateFollow) {
        when {
            animateFollow -> {
                programmatic = true
                delay(
                    scrollDurationMs.toLong() +
                        lyricRippleDelayMs(RIPPLE_MAX_STEPS, staggerDelayMs, staggerEnabled),
                )
                programmatic = false
            }
            else -> programmatic = false
        }
    }

    val durationState = rememberUpdatedState(scrollDurationMs)
    val browseBoundsState = rememberUpdatedState(minBrowse to maxBrowse)

    Box(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .pointerInput(linesKey) {
                val velocityTracker = VelocityTracker()
                detectVerticalDragGestures(
                    onDragStart = {
                        returnJob?.cancel()
                        followPaused = true
                        browsing = true
                        velocityTracker.resetTracking()
                    },
                    onDragEnd = {
                        browsing = false
                        val velocity = velocityTracker.calculateVelocity().y
                        returnJob = scope.launch {
                            browse.animateDecay(velocity, exponentialDecay())
                            delay(MANUAL_PAUSE_MS)
                            followPaused = false
                            browse.animateTo(
                                targetValue = 0f,
                                animationSpec = tween(
                                    durationMillis = durationState.value.coerceAtLeast(0),
                                    easing = FastOutSlowInEasing,
                                ),
                            )
                        }
                    },
                    onDragCancel = {
                        browsing = false
                        returnJob = scope.launch {
                            delay(MANUAL_PAUSE_MS)
                            followPaused = false
                            browse.animateTo(
                                targetValue = 0f,
                                animationSpec = tween(
                                    durationMillis = durationState.value.coerceAtLeast(0),
                                    easing = FastOutSlowInEasing,
                                ),
                            )
                        }
                    },
                ) { change, dragAmount ->
                    change.consume()
                    velocityTracker.addPosition(change.uptimeMillis, change.position)
                    val (min, max) = browseBoundsState.value
                    scope.launch {
                        browse.snapTo((browse.value + dragAmount).coerceIn(min, max))
                    }
                }
            },
    ) {
        for (slot in firstSlot..lastSlot) {
            key(slot) {
                val targetY = tops[slot] + anchorOffset
                // 每行一个 Animatable（坤音法核心）：初值即目标，
                // 入窗行不飞入；换行各行独立 animateTo + ripple 延迟
                val anim = remember(linesKey, slot) { Animatable(targetY) }
                val lastFollow = remember(linesKey, slot) {
                    mutableIntStateOf(safeFollow)
                }
                LaunchedEffect(targetY, animateFollow) {
                    val followChanged = lastFollow.intValue != safeFollow
                    lastFollow.intValue = safeFollow
                    when {
                        !animateFollow -> anim.snapTo(targetY)
                        else -> {
                            when {
                                followChanged -> delay(
                                    lyricRippleDelayMs(
                                        distance = slot - safeFollow,
                                        staggerDelayMs = staggerDelayMs,
                                        enabled = staggerEnabled,
                                    ),
                                )
                                else -> Unit
                            }
                            anim.animateTo(
                                targetValue = targetY,
                                animationSpec = tween(
                                    durationMillis = scrollDurationMs,
                                    easing = FastOutSlowInEasing,
                                ),
                            )
                        }
                    }
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .onSizeChanged { size ->
                            val measured = size.height.toFloat()
                            when {
                                abs(heights[slot] - measured) > 0.5f ->
                                    heights[slot] = measured
                                else -> Unit
                            }
                        }
                        .offset {
                            // browse 只在布局阶段叠加：拖拽逐帧不重组、
                            // 不重启每行 effect，手指 1:1 跟手；
                            // offset 让点按与语义 bounds 都跟随行位置
                            IntOffset(0, (anim.value + browse.value).roundToInt())
                        },
                ) {
                    when {
                        slot == 0 -> preludeContent()
                        else -> lineContent(slot - 1, browsing, programmatic)
                    }
                }
            }
        }
    }
}

private const val RIPPLE_MAX_STEPS = 5
private const val MANUAL_PAUSE_MS = 3_000L
private const val PLACED_DELAY_MS = 80L

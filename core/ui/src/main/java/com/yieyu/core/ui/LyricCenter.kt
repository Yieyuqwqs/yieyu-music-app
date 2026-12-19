package com.yieyu.core.ui

import android.os.SystemClock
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

/** 歌词锚点定位（借鉴坤音 / music-lyric-player 的每行 Animatable 法）；
 * 每行一个 Animatable、无回位按钮；背景不参与模糊。 */

/** 锚点位置（当前行目标中心）仍走 C++ 纯数学（lyric_center.h，经 [NativeLyricCenter]）；
 * so 不可用时兜底公式同口径：默认屏幕正中心换算、偏移钳制。公式改动须两边同步。 */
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

/** 整列锚点偏移：锚点 - 当前行中心，rint 到整像素。每行目标 = tops[i] + 本偏移，
 * 当前行中心构造上恰在锚点。 */
fun lyricAnchorOffsetPx(
    anchorPx: Float,
    activeTopPx: Float,
    activeHeightPx: Float,
): Float = Math.rint(
    (anchorPx - (activeTopPx + activeHeightPx / 2f)).toDouble(),
).toFloat()

/** 全局歌词偏移统一口径：沉浸/歌词窗/底栏三处共用，正=歌词提前 */
fun lyricOffsetPositionMs(positionMs: Long, globalOffsetMs: Int): Long =
    positionMs + globalOffsetMs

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

/** ripple 出发门：deadline 按跟随行钉死，effect 被 targetY 抖动重启
 * 只等剩余延迟，交错延迟不被重启吃掉；开关关掉延迟清零立刻出发。 */
class LyricRippleGate {
    private var follow = Int.MIN_VALUE
    private var startMs = 0L
    private var delayMs = 0L
    private var animDeadlineMs = 0L

    fun remainingMs(
        follow: Int,
        delayMs: Long,
        nowMs: Long,
        durationMs: Long = 0L,
    ): Long {
        when {
            follow != this.follow -> {
                this.follow = follow
                startMs = nowMs
                this.delayMs = delayMs
                animDeadlineMs = nowMs + delayMs + durationMs
            }
            else -> this.delayMs = delayMs
        }
        return (startMs + this.delayMs - nowMs).coerceAtLeast(0L)
    }

    /** 同一跟随行内 effect 被行高回填抖动重启时只续跑剩余时长，不重跑整段 */
    fun animationRemainingMs(nowMs: Long, fallbackMs: Long): Long =
        (animDeadlineMs - nowMs).takeIf { it > 0L } ?: fallbackMs

    fun reset(follow: Int) {
        this.follow = follow
        startMs = 0L
        delayMs = 0L
        animDeadlineMs = 0L
    }
}

/** 锚点歌词列。 */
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
    LaunchedEffect(
        safeFollow, animateFollow, staggerEnabled, staggerDelayMs, scrollDurationMs,
    ) {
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
                            browse.animateTo(
                                targetValue = 0f,
                                animationSpec = tween(
                                    durationMillis = durationState.value.coerceAtLeast(0),
                                    easing = FastOutSlowInEasing,
                                ),
                            )
                            followPaused = false
                        }
                    },
                    onDragCancel = {
                        browsing = false
                        returnJob = scope.launch {
                            delay(MANUAL_PAUSE_MS)
                            browse.animateTo(
                                targetValue = 0f,
                                animationSpec = tween(
                                    durationMillis = durationState.value.coerceAtLeast(0),
                                    easing = FastOutSlowInEasing,
                                ),
                            )
                            followPaused = false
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
            key(linesKey, slot) {
                val targetY = tops[slot] + anchorOffset
                // 每行一个 Animatable（坤音法核心）：初值即目标，
                // 入窗行不飞入；换行各行独立 animateTo + ripple 延迟
                val anim = remember(linesKey, slot) { Animatable(targetY) }
                val rippleGate = remember(linesKey, slot) { LyricRippleGate() }
                // 动效参数作 key：开关/延迟/时长拨动立刻吃新值，不等下一行
                LaunchedEffect(
                    targetY, animateFollow, staggerEnabled, staggerDelayMs, scrollDurationMs,
                ) {
                    when {
                        !animateFollow -> {
                            rippleGate.reset(safeFollow)
                            anim.snapTo(targetY)
                        }
                        else -> {
                            delay(
                                rippleGate.remainingMs(
                                    follow = safeFollow,
                                    delayMs = lyricRippleDelayMs(
                                        distance = slot - safeFollow,
                                        staggerDelayMs = staggerDelayMs,
                                        enabled = staggerEnabled,
                                    ),
                                    nowMs = SystemClock.uptimeMillis(),
                                    durationMs = scrollDurationMs.toLong(),
                                ),
                            )
                            anim.animateTo(
                                targetValue = targetY,
                                animationSpec = tween(
                                    durationMillis = rippleGate.animationRemainingMs(
                                        SystemClock.uptimeMillis(),
                                        scrollDurationMs.toLong(),
                                    ).toInt().coerceAtLeast(0),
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
                            // browse 只在布局阶段叠加：拖拽逐帧不重组、不重启每行 effect，手指 1:1 跟手；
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

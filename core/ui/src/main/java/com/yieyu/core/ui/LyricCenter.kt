package com.yieyu.core.ui

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import com.yieyu.core.domain.model.LyricCenterBasis
import com.yieyu.core.domain.model.LyricCenterReference
import com.yieyu.core.nativebridge.NativeLyricCenter
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * 歌词居中控制器（推翻重做，旧 LyricFollow 整项删除）。
 *
 * 旧实现改不好的结构原因：跟随 effect 以 activeIndex/几何/手指状态
 * 为 key 反复取消重启，叠加几何去抖、单向钳制、居中重试、fingerDown
 * 看门狗、成功才提交 previousActiveIndex 等层层补丁——任一环卡住
 * （手指状态送不到、几何不稳定、残差被钳）当前行就一路沉到屏幕
 * 最底下，设置改了也不回中心。
 *
 * 新结构只有一个控制器协程，终身不重启：
 * - snapshotFlow 监听「目标行 / 目标中心 / 视口 / 动效设置」，
 *   任一变化只触发一次居中运行，运行中逐帧读最新输入，
 *   换行、改设置、翻页长高、测量修正全被同一闭环吸收；
 * - 每帧以可见项实际 offset/size 重测偏差，临界阻尼弹簧步进，
 *   速度跨句保留在状态里：每句自然落到目标中心（默认屏幕正中心），
 *   单调收敛不过冲、不回跳、不攒残差、不僵硬一跳一停；
 * - 双向居中无钳制：偏上偏下都平滑回中心；
 * - 目标不在可见区按最近可见行外推偏差连续滚入，进布局后自动
 *   切实测；超时未落稳直接精确吸附兜底，绝不沉底；
 * - 手动滚动只是一个输入信号：手指/惯性期间暂停，停稳 3 秒后
 *   同一控制器自己回来居中（无回位按钮）；手指状态丢失按时间
 *   过期自愈，不靠布尔闩锁。
 * 字体景深羽化在行级焦点层（LyricAnimation），背景不参与模糊。
 */

/**
 * 居中数学全部在 C++ 纯数学（lyric_center.h，经 [NativeLyricCenter]）：
 * 目标中心/内边距/偏差/行高估算/粗落点/弹簧/落稳/手动判定。
 * 这里只留薄转发与 so 不可用时的结构兜底（视口中心 + 精确吸附），
 * 不复制一份 Kotlin 公式与 C++ 双口径漂移。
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
    else -> viewportPx / 2f
}

fun lyricWindowCenterPx(viewportPx: Float, offsetPercent: Float): Float = when {
    NativeLyricCenter.isAvailable ->
        NativeLyricCenter.windowCenterPx(viewportPx, offsetPercent)
    else -> viewportPx / 2f
}

fun lyricContentPaddingPx(viewportPx: Float, desiredCenterPx: Float): Float = when {
    NativeLyricCenter.isAvailable ->
        NativeLyricCenter.contentPaddingPx(viewportPx, desiredCenterPx)
    else -> viewportPx / 2f
}

/** 歌词行下标 → LazyColumn 下标（前奏呼吸点占一个 item 时整体后移） */
fun lyricLazyIndex(activeIndex: Int, hasPreludeItem: Boolean): Int =
    when {
        activeIndex < 0 -> 0
        hasPreludeItem -> activeIndex + 1
        else -> activeIndex
    }

class LyricCenterState internal constructor(val listState: LazyListState) {
    internal var fingerDown by mutableStateOf(false)
    internal var scrollInProgress by mutableStateOf(false)
    internal var programmaticScroll by mutableStateOf(false)
    internal var fingerDownAtMs by mutableLongStateOf(0L)
    internal var manualPauseUntilMs by mutableLongStateOf(0L)
    internal var programmaticGraceUntilMs = 0L

    // 弹簧速度跨句保留；placed = 首帧已精确落位（之后才走弹簧）
    internal var velocityPxPerSec = 0f
    internal var placed = false

    /** 手动滚动中（手指按住或惯性滑动）：模糊半径临时收敛用 */
    val manualScrolling: Boolean
        get() = manualActiveNative(
            nowMs = System.currentTimeMillis(),
            fingerDownAtMs = fingerDownAtMs,
            manualPauseUntilMs = 0L,
            scrollInProgress = scrollInProgress,
            programmaticScroll = programmaticScroll,
            programmaticGraceUntilMs = programmaticGraceUntilMs,
        )

    /** 程序跟随滚动中：模糊半径直接落档用 */
    val programmaticScrolling: Boolean
        get() = scrollInProgress && programmaticScroll

    private fun manualActive(nowMs: Long): Boolean = manualActiveNative(
        nowMs = nowMs,
        fingerDownAtMs = fingerDownAtMs,
        manualPauseUntilMs = manualPauseUntilMs,
        scrollInProgress = scrollInProgress,
        programmaticScroll = programmaticScroll,
        programmaticGraceUntilMs = programmaticGraceUntilMs,
    )

    private fun manualActiveNative(
        nowMs: Long,
        fingerDownAtMs: Long,
        manualPauseUntilMs: Long,
        scrollInProgress: Boolean,
        programmaticScroll: Boolean,
        programmaticGraceUntilMs: Long,
    ): Boolean = when {
        NativeLyricCenter.isAvailable -> NativeLyricCenter.manualActive(
            nowMs, fingerDownAtMs, manualPauseUntilMs,
            scrollInProgress, programmaticScroll, programmaticGraceUntilMs,
        )
        // so 不可用：与 native 同口径的时间判定——手指按下超时且没在滚
        // 视为 DragInteraction 丢失自动过期，否则 awaitManualEnd 永等、
        // 歌词再也不居中（正是新控制器要根除的沉底路径）
        else -> (fingerDownAtMs > 0L &&
            (scrollInProgress || nowMs - fingerDownAtMs < MANUAL_PAUSE_MS)) ||
            nowMs < manualPauseUntilMs ||
            (scrollInProgress && !programmaticScroll &&
                nowMs > programmaticGraceUntilMs)
    }

    /** 当前行距目标中心的偏差；不在可见区按最近可见行外推，无可见项为 null */
    private fun deltaPx(
        targetIndex: Int,
        desiredCenterPx: Float,
        estimatedItemPx: Float,
    ): Float? {
        val visible = listState.layoutInfo.visibleItemsInfo
        val item = visible.firstOrNull { it.index == targetIndex }
        val anchor = item ?: visible.minByOrNull { abs(it.index - targetIndex) }
        return anchor?.let {
            val estimatePx = estimatedItemPxNative(visible, estimatedItemPx)
            when {
                NativeLyricCenter.isAvailable -> NativeLyricCenter.estimatedDeltaPx(
                    targetIndex, it.index, it.offset, it.size,
                    estimatePx, desiredCenterPx,
                )
                else -> it.offset + it.size / 2f +
                    (targetIndex - it.index) * estimatePx - desiredCenterPx
            }
        }
    }

    private fun estimatedItemPxNative(
        visible: List<androidx.compose.foundation.lazy.LazyListItemInfo>,
        fallbackPx: Float,
    ): Float = when {
        NativeLyricCenter.isAvailable -> NativeLyricCenter.estimatedItemPx(
            IntArray(visible.size) { visible[it].size },
            fallbackPx,
        )
        else -> fallbackPx
    }

    private fun coarseOffsetNative(
        desiredCenterPx: Float,
        estimatedItemPx: Float,
        contentPaddingPx: Float,
    ): Int = when {
        NativeLyricCenter.isAvailable -> NativeLyricCenter.coarseScrollOffsetPx(
            desiredCenterPx, estimatedItemPx, contentPaddingPx,
        )
        else -> -(desiredCenterPx - estimatedItemPx / 2f - contentPaddingPx)
            .roundToInt()
    }

    private suspend fun programmatic(block: suspend () -> Unit) {
        programmaticScroll = true
        try {
            block()
        } finally {
            programmaticScroll = false
            programmaticGraceUntilMs = System.currentTimeMillis() + PROGRAMMATIC_GRACE_MS
        }
    }

    /** 等手动浏览结束（手指/惯性 + 停稳暂停期）；卡死手指状态在此过期清掉 */
    private suspend fun awaitManualEnd() {
        while (manualActive(System.currentTimeMillis())) {
            delay(MANUAL_POLL_MS)
        }
        fingerDown = false
        fingerDownAtMs = 0L
    }

    /**
     * 精确吸附到中心：不在可见区先粗落点进布局，再按实测偏差
     * 一次滚到位。首帧落位、关动效、弹簧超时兜底共用这一条路。
     */
    private suspend fun snapToCenter(
        targetIndex: Int,
        desiredCenterPx: Float,
        contentPaddingPx: Float,
        estimatedItemPx: Float,
    ) {
        velocityPxPerSec = 0f
        repeat(SNAP_FRAMES) {
            val visible = listState.layoutInfo.visibleItemsInfo
            val item = visible.firstOrNull { it.index == targetIndex }
            when {
                item == null -> programmatic {
                    listState.scrollToItem(
                        targetIndex,
                        coarseOffsetNative(
                            desiredCenterPx,
                            estimatedItemPxNative(visible, estimatedItemPx),
                            contentPaddingPx,
                        ),
                    )
                }
                else -> {
                    val delta = item.offset + item.size / 2f - desiredCenterPx
                    programmatic { listState.scrollBy(delta) }
                    return
                }
            }
            withFrameNanos { }
        }
    }

    /**
     * 弹簧连续居中：逐帧重测偏差（读最新目标行/中心，换行与
     * 几何变化中途被吸收）、临界阻尼步进、速度跨句保留。
     * 手动接管立即让路；超时未落稳吸附兜底，绝不沉底。
     */
    private suspend fun springToCenter(
        targetIndexState: State<Int>,
        desiredCenterState: State<Float>,
        contentPaddingState: State<Float>,
        estimatedItemPx: Float,
        scrollDurationMs: Int,
    ) {
        val omega = NativeLyricCenter.springOmega(scrollDurationMs)
        val capMs = (scrollDurationMs * 4f).coerceAtLeast(MIN_SPRING_CAP_MS)
        var elapsedMs = 0f
        var lastFrameNanos = withFrameNanos { it }
        while (elapsedMs < capMs) {
            val frameNanos = withFrameNanos { it }
            val dtSec = ((frameNanos - lastFrameNanos) / 1_000_000_000f)
                .coerceIn(0.001f, 0.05f)
            lastFrameNanos = frameNanos
            elapsedMs += dtSec * 1000f
            when {
                manualActive(System.currentTimeMillis()) -> {
                    velocityPxPerSec = 0f
                    return
                }
                else -> Unit
            }
            val targetIndex = targetIndexState.value
            val desiredCenterPx = desiredCenterState.value
            val delta = deltaPx(targetIndex, desiredCenterPx, estimatedItemPx)
                ?: continue
            when {
                NativeLyricCenter.settled(delta, velocityPxPerSec) -> {
                    programmatic { listState.scrollBy(delta) }
                    velocityPxPerSec = 0f
                    return
                }
                else -> {
                    val (step, velocity) = NativeLyricCenter.springStep(
                        delta,
                        velocityPxPerSec,
                        dtSec,
                        omega,
                    )
                    programmatic { listState.scrollBy(step) }
                    velocityPxPerSec = velocity
                }
            }
        }
        snapToCenter(
            targetIndex = targetIndexState.value,
            desiredCenterPx = desiredCenterState.value,
            contentPaddingPx = contentPaddingState.value,
            estimatedItemPx = estimatedItemPx,
        )
    }

    /** 一次居中运行：等手动结束 → 首帧/关动效吸附，否则弹簧 */
    internal suspend fun center(
        targetIndexState: State<Int>,
        desiredCenterState: State<Float>,
        contentPaddingState: State<Float>,
        estimatedItemPx: Float,
        animationEnabledState: State<Boolean>,
        scrollDurationState: State<Int>,
    ) {
        awaitManualEnd()
        val targetIndex = targetIndexState.value
        val total = listState.layoutInfo.totalItemsCount
        when {
            targetIndex < 0 || (total > 0 && targetIndex >= total) -> return
            !placed || !animationEnabledState.value ||
                !NativeLyricCenter.isAvailable -> snapToCenter(
                targetIndex = targetIndex,
                desiredCenterPx = desiredCenterState.value,
                contentPaddingPx = contentPaddingState.value,
                estimatedItemPx = estimatedItemPx,
            )
            else -> springToCenter(
                targetIndexState = targetIndexState,
                desiredCenterState = desiredCenterState,
                contentPaddingState = contentPaddingState,
                estimatedItemPx = estimatedItemPx,
                scrollDurationMs = scrollDurationState.value,
            )
        }
        placed = true
    }
}

/** 控制器输入快照：任一变化触发一次居中运行 */
private data class LyricCenterRequest(
    val targetIndex: Int,
    val desiredCenterPx: Int,
    val viewportPx: Int,
    val animationEnabled: Boolean,
    val scrollDurationMs: Int,
)

/**
 * 记住居中状态并启动唯一控制器。调用方只负责给当前目标行、
 * 视口与目标中心（px）、内容内边距，并把 [LyricCenterState.listState]
 * 交给 LazyColumn。
 */
@Composable
fun rememberLyricCenterState(
    linesKey: Any?,
    targetIndex: Int,
    viewportPx: Float,
    desiredCenterPx: Float,
    contentPaddingPx: Float,
    estimatedItemPx: Float,
    animationEnabled: Boolean,
    scrollDurationMs: Int = DEFAULT_SCROLL_DURATION_MS,
): LyricCenterState {
    val center = key(linesKey) {
        val listState = rememberLazyListState(
            initialFirstVisibleItemIndex = targetIndex.coerceAtLeast(0),
        )
        remember { LyricCenterState(listState) }
    }
    val listState = center.listState

    val targetIndexState = rememberUpdatedState(targetIndex)
    val desiredCenterState = rememberUpdatedState(desiredCenterPx)
    val contentPaddingState = rememberUpdatedState(contentPaddingPx)
    val animationEnabledState = rememberUpdatedState(animationEnabled)
    val scrollDurationState = rememberUpdatedState(scrollDurationMs)
    val viewportState = rememberUpdatedState(viewportPx)
    // 行高估算随密度变化（折叠屏展开/显示大小调整）：控制器 effect 不重启，
    // 必须读最新值，不能捕获首帧的估算一直用下去
    val estimatedItemPxState = rememberUpdatedState(estimatedItemPx)

    // 输入信号一：手指拖拽（按下/松手只记时间戳，判定在控制器）
    LaunchedEffect(center, linesKey) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    center.fingerDown = true
                    center.fingerDownAtMs = System.currentTimeMillis()
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    center.fingerDown = false
                    center.fingerDownAtMs = 0L
                    center.manualPauseUntilMs =
                        System.currentTimeMillis() + MANUAL_PAUSE_MS
                }
                else -> Unit
            }
        }
    }
    // 输入信号二：滚动停稳（含惯性结束）才起恢复计时
    LaunchedEffect(center, linesKey) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            val wasScrolling = center.scrollInProgress
            center.scrollInProgress = scrolling
            val manual = !center.programmaticScroll &&
                System.currentTimeMillis() > center.programmaticGraceUntilMs
            when {
                !scrolling && wasScrolling && manual ->
                    center.manualPauseUntilMs =
                        System.currentTimeMillis() + MANUAL_PAUSE_MS
                else -> Unit
            }
        }
    }
    // 唯一控制器：输入变化触发居中运行，运行中读最新输入；
    // 新输入打断旧运行（速度保留在状态里，续接不僵硬）
    LaunchedEffect(center, linesKey) {
        snapshotFlow {
            LyricCenterRequest(
                targetIndex = targetIndexState.value,
                desiredCenterPx = desiredCenterState.value.roundToInt(),
                viewportPx = viewportState.value.roundToInt(),
                animationEnabled = animationEnabledState.value,
                scrollDurationMs = scrollDurationState.value,
            )
        }.collect {
            center.center(
                targetIndexState = targetIndexState,
                desiredCenterState = desiredCenterState,
                contentPaddingState = contentPaddingState,
                estimatedItemPx = estimatedItemPxState.value,
                animationEnabledState = animationEnabledState,
                scrollDurationState = scrollDurationState,
            )
        }
    }
    return center
}

private const val DEFAULT_SCROLL_DURATION_MS = 380
private const val MANUAL_PAUSE_MS = 3_000L
private const val MANUAL_POLL_MS = 50L
private const val PROGRAMMATIC_GRACE_MS = 300L
private const val MIN_SPRING_CAP_MS = 1_200f
private const val SNAP_FRAMES = 8

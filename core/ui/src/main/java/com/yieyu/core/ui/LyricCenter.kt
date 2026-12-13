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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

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
 *   同一控制器自己回来居中（无回位按钮），手动接管取消程序
 *   滚动也不杀控制器、同一请求续跑；手指状态丢失按时间过期
 *   自愈，不靠布尔闩锁。
 * 字体景深羽化在行级焦点层（LyricAnimation），背景不参与模糊。
 */

/**
 * 居中数学全部在 C++ 纯数学（lyric_center.h，经 [NativeLyricCenter]）：
 * 目标中心/内边距/偏差/行高估算/粗落点/弹簧/落稳/手动判定。
 * 这里只留薄转发；so 不可用时兜底公式与 lyric_center.h 同口径
 * （屏幕正中心换算/偏移钳制/半屏内边距），落点不因 so 缺席
 * 退回歌词区域中心——旧兜底恒取视口中心，当前行系统性偏下
 * 一截，看着就像居中没生效。公式改动须两边同步，C++ 侧由
 * lyric_center_host_test.cpp 钉住。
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

fun lyricContentPaddingPx(viewportPx: Float, desiredCenterPx: Float): Float = when {
    NativeLyricCenter.isAvailable ->
        NativeLyricCenter.contentPaddingPx(viewportPx, desiredCenterPx)
    else -> maxOf(desiredCenterPx, viewportPx - desiredCenterPx)
        .coerceAtLeast(0f)
}

/** 目标行实测中心距目标中心的偏差（px）：正=偏下，负=偏上 */
fun lyricLandingDeltaPx(
    itemOffsetPx: Int,
    itemSizePx: Int,
    desiredCenterPx: Float,
): Float = itemOffsetPx + itemSizePx / 2f - desiredCenterPx

/**
 * 落点复查判定：居中运行结束不等于落到中心——滚动被布局变化
 * 吸收、粗落点估算偏差、目标行不在可见区时，旧实现直接返回，
 * 落点偏了就一直偏到下一句。完成前必须实测：不可见（null）
 * 或偏出容差都要再居中，容差内才算真完成。
 */
fun lyricLandingNeedsRecheck(
    measuredDeltaPx: Float?,
    tolerancePx: Float = LANDING_TOLERANCE_PX,
): Boolean = measuredDeltaPx == null || abs(measuredDeltaPx) > tolerancePx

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

    /**
     * 当前行距目标中心的偏差；不在可见区按最近可见行外推，无可见项为 null。
     * 外推步长是行距（行高 + Arrangement 间距）不是行高：间距不算进去，
     * 远距离 seek 时偏差按每行一个间距系统性低估，弹簧追半天追不上。
     */
    /**
     * item 的视觉 offset（列表视口坐标）：visibleItemsInfo.offset
     * 以 contentPadding 起点为原点（viewportStartOffset =
     * -beforeContentPadding），视觉位置 = offset - viewportStartOffset。
     * 此前三处测量都拿原始 offset 当视口坐标，当前行系统性沉底
     * 恰好一个 contentPadding 量（≥半个视口，压在列表底边），
     * 落点复查用同一套错坐标还盖章通过——居中改多少轮都不对
     * 的根因。坐标转换只此一处，三处测量共用。
     */
    private fun visualOffsetPx(
        item: androidx.compose.foundation.lazy.LazyListItemInfo,
    ): Int = item.offset - listState.layoutInfo.viewportStartOffset

    private fun deltaPx(
        targetIndex: Int,
        desiredCenterPx: Float,
        estimatedItemPx: Float,
        itemSpacingPx: Float,
    ): Float? {
        val visible = listState.layoutInfo.visibleItemsInfo
        val item = visible.firstOrNull { it.index == targetIndex }
        val anchor = item ?: visible.minByOrNull { abs(it.index - targetIndex) }
        return anchor?.let {
            val estimatePx =
                estimatedItemPxNative(visible, estimatedItemPx) + itemSpacingPx
            val anchorOffsetPx = visualOffsetPx(it)
            when {
                NativeLyricCenter.isAvailable -> NativeLyricCenter.estimatedDeltaPx(
                    targetIndex, it.index, anchorOffsetPx, it.size,
                    estimatePx, desiredCenterPx,
                )
                else -> anchorOffsetPx + it.size / 2f +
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

    /** 目标行实测落点偏差；不在可见区为 null（不拿外推冒充落点） */
    private fun measuredLandingDeltaPx(
        targetIndex: Int,
        desiredCenterPx: Float,
    ): Float? = listState.layoutInfo.visibleItemsInfo
        .firstOrNull { it.index == targetIndex }
        ?.let { lyricLandingDeltaPx(visualOffsetPx(it), it.size, desiredCenterPx) }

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
                    val delta = visualOffsetPx(item) + item.size / 2f - desiredCenterPx
                    programmatic { listState.scrollBy(delta) }
                    return
                }
            }
            withFrameNanos { }
        }
    }

    /**
     * so 不可用时的动画兜底（借鉴大厂单机制：半屏内边距 +
     * animateScrollToItem 带 scrollOffset 落点，框架自带弹簧）：
     * 落点偏移按目标行实测高（可见时）或中位数估算，动画后
     * 再走吸附的实测偏差精确校正一帧，变高行不留半行误差。
     */
    private suspend fun animateToCenter(
        targetIndex: Int,
        desiredCenterPx: Float,
        contentPaddingPx: Float,
        estimatedItemPx: Float,
    ) {
        val visible = listState.layoutInfo.visibleItemsInfo
        val itemPx = visible.firstOrNull { it.index == targetIndex }
            ?.size?.toFloat()
            ?: estimatedItemPxNative(visible, estimatedItemPx)
        programmatic {
            listState.animateScrollToItem(
                targetIndex,
                coarseOffsetNative(desiredCenterPx, itemPx, contentPaddingPx),
            )
        }
        snapToCenter(
            targetIndex = targetIndex,
            desiredCenterPx = desiredCenterPx,
            contentPaddingPx = contentPaddingPx,
            estimatedItemPx = estimatedItemPx,
        )
    }

    /**
     * 弹簧连续居中：逐帧重测偏差（读最新目标行/中心，换行与
     * 几何变化中途被吸收）、临界阻尼步进、速度跨句保留。
     * 手动接管立即让路并返回 false（调用方等手动结束后续跑
     * 同一请求，不靠下一句换行才回中心）；超时未落稳吸附
     * 兜底，绝不沉底。
     */
    private suspend fun springToCenter(
        targetIndexState: State<Int>,
        desiredCenterState: State<Float>,
        contentPaddingState: State<Float>,
        estimatedItemPx: Float,
        itemSpacingState: State<Float>,
        scrollDurationMs: Int,
    ): Boolean {
        val omega = NativeLyricCenter.springOmega(scrollDurationMs)
        val capMs = (scrollDurationMs * 4f).coerceAtLeast(MIN_SPRING_CAP_MS)
        var elapsedMs = 0f
        var lastFrameNanos = withFrameNanos { it }
        // 程序滚动标志整段运行只置一次：逐帧 true→false 翻转
        // snapshot state 会让整列可见行每帧两次重组、模糊 effect
        // 反复重启，弹簧本身丝滑也读成僵硬
        // 远距离 seek/拖远返回：偏差超一屏先粗落点到邻近再
        // 弹簧，峰值速度不再无上限整列飞掠
        val farDelta = deltaPx(
            targetIndexState.value, desiredCenterState.value,
            estimatedItemPx, itemSpacingState.value,
        )
        when {
            farDelta != null &&
                abs(farDelta) > contentPaddingState.value * 1.5f -> {
                snapToCenter(
                    targetIndexState.value, desiredCenterState.value,
                    contentPaddingState.value, estimatedItemPx,
                )
                velocityPxPerSec = 0f
            }
            else -> Unit
        }
        programmaticScroll = true
        try {
        while (elapsedMs < capMs) {
            val frameNanos = withFrameNanos { it }
            val dtSec = ((frameNanos - lastFrameNanos) / 1_000_000_000f)
                .coerceIn(0.001f, 0.05f)
            lastFrameNanos = frameNanos
            elapsedMs += dtSec * 1000f
            when {
                manualActive(System.currentTimeMillis()) -> {
                    velocityPxPerSec = 0f
                    return false
                }
                else -> Unit
            }
            val targetIndex = targetIndexState.value
            val desiredCenterPx = desiredCenterState.value
            val delta = deltaPx(
                targetIndex,
                desiredCenterPx,
                estimatedItemPx,
                itemSpacingState.value,
            ) ?: continue
            when {
                NativeLyricCenter.settled(delta, velocityPxPerSec) -> {
                    listState.scrollBy(delta)
                    velocityPxPerSec = 0f
                    return true
                }
                else -> {
                    val (step, velocity) = NativeLyricCenter.springStep(
                        delta,
                        velocityPxPerSec,
                        dtSec,
                        omega,
                    )
                    listState.scrollBy(step)
                    velocityPxPerSec = velocity
                }
            }
        }
        } finally {
            programmaticScroll = false
            programmaticGraceUntilMs =
                System.currentTimeMillis() + PROGRAMMATIC_GRACE_MS
        }
        snapToCenter(
            targetIndex = targetIndexState.value,
            desiredCenterPx = desiredCenterState.value,
            contentPaddingPx = contentPaddingState.value,
            estimatedItemPx = estimatedItemPx,
        )
        return true
    }

    /**
     * 一次居中运行：等手动结束 → 首帧/关动效吸附、so 不可用
     * 框架动画兜底、否则弹簧。手动接管（弹簧让路，或用户拖拽
     * 以 UserInput 优先级取消程序滚动抛 CancellationException）
     * 不结束本次请求：等手动停稳后在同一请求内续跑——旧实现
     * 取消异常直接穿透 collect 杀死唯一控制器协程，此后整首歌
     * 再不居中、当前行一路沉底；手动让路后也要等下一句换行
     * 才有新请求，暂停/长间奏时永远不回中心。控制器自身被
     * 取消（切歌/离页）由 ensureActive 原样上抛，不误吞。
     * 每次运行结束还要落点复查（实测偏差，见
     * [lyricLandingNeedsRecheck]）：完成不等于居中，偏出容差
     * 同一请求内精确纠偏，有界次数后才返回。
     */
    internal suspend fun center(
        targetIndexState: State<Int>,
        desiredCenterState: State<Float>,
        contentPaddingState: State<Float>,
        estimatedItemPx: Float,
        itemSpacingState: State<Float>,
        animationEnabledState: State<Boolean>,
        scrollDurationState: State<Int>,
    ) {
        var rechecks = 0
        var attemptedTargetIndex = targetIndexState.value
        while (true) {
            val completed = try {
                awaitManualEnd()
                val targetIndex = targetIndexState.value
                attemptedTargetIndex = targetIndex
                val total = listState.layoutInfo.totalItemsCount
                when {
                    // total==0：无歌词时 LazyColumn 未挂载，
                    // 对未挂载 listState 调 scrollToItem 会崩
                    total == 0 || targetIndex < 0 ||
                        targetIndex >= total -> true
                    // 落点复查没过：精确吸附纠偏，不再走弹簧慢慢追
                    rechecks > 0 -> {
                        snapToCenter(
                            targetIndex = targetIndex,
                            desiredCenterPx = desiredCenterState.value,
                            contentPaddingPx = contentPaddingState.value,
                            estimatedItemPx = estimatedItemPx,
                        )
                        placed = true
                        true
                    }
                    !placed || !animationEnabledState.value -> {
                        snapToCenter(
                            targetIndex = targetIndex,
                            desiredCenterPx = desiredCenterState.value,
                            contentPaddingPx = contentPaddingState.value,
                            estimatedItemPx = estimatedItemPx,
                        )
                        placed = true
                        true
                    }
                    !NativeLyricCenter.isAvailable -> {
                        animateToCenter(
                            targetIndex = targetIndex,
                            desiredCenterPx = desiredCenterState.value,
                            contentPaddingPx = contentPaddingState.value,
                            estimatedItemPx = estimatedItemPx,
                        )
                        placed = true
                        true
                    }
                    else -> springToCenter(
                        targetIndexState = targetIndexState,
                        desiredCenterState = desiredCenterState,
                        contentPaddingState = contentPaddingState,
                        estimatedItemPx = estimatedItemPx,
                        itemSpacingState = itemSpacingState,
                        scrollDurationMs = scrollDurationState.value,
                    )
                }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                velocityPxPerSec = 0f
                false
            }
            when {
                !completed -> Unit
                else -> {
                    // 落点复查：等一帧让滚动落进布局，再实测目标行
                    // 中心；布局随后变化（底部控制区收缩/译文行高）
                    // 也在短延迟后复测一次。偏出容差或不可见就在
                    // 同一请求内精确纠偏（有界次数，防布局抖动死循环），
                    // 不把残差留给下一句。复查期间换行交给下一轮
                    // 弹簧自然跟随；手动接管则让路续跑。
                    // null = 手动接管打断复查：不算落点失败、不消耗
                    // 纠偏次数，等手动停稳后同一请求续跑
                    val verified: Boolean? = try {
                        withFrameNanos { }
                        delay(LANDING_RECHECK_DELAY_MS)
                        val targetIndex = targetIndexState.value
                        val total = listState.layoutInfo.totalItemsCount
                        when {
                            manualActive(System.currentTimeMillis()) -> null
                            // 复查期间已换行：新请求已在 collect 队列，
                            // 交给下一轮弹簧自然跟随，不吸附跳过去
                            targetIndex != attemptedTargetIndex -> true
                            total == 0 || targetIndex < 0 ||
                                targetIndex >= total -> true
                            else -> !lyricLandingNeedsRecheck(
                                measuredLandingDeltaPx(
                                    targetIndex,
                                    desiredCenterState.value,
                                ),
                            )
                        }
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        velocityPxPerSec = 0f
                        null
                    }
                    when {
                        verified == true ||
                            rechecks >= MAX_LANDING_RECHECKS -> return
                        verified == false -> rechecks++
                        // 手动接管打断：清复查计数，停稳回位走弹簧
                        // 丝滑滑回，不走吸附瞬间跳一下
                        else -> rechecks = 0
                    }
                }
            }
        }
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
    /** LazyColumn Arrangement 行间距（px）：外推行距用，无间距传 0 */
    itemSpacingPx: Float = 0f,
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
    val itemSpacingState = rememberUpdatedState(itemSpacingPx)

    // 输入信号一：手指拖拽（按下/松手只记时间戳，判定在控制器）
    LaunchedEffect(center, linesKey) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    center.fingerDown = true
                    center.fingerDownAtMs = System.currentTimeMillis()
                }
                is DragInteraction.Stop -> {
                    center.fingerDown = false
                    center.fingerDownAtMs = 0L
                    center.manualPauseUntilMs =
                        System.currentTimeMillis() + MANUAL_PAUSE_MS
                }
                // Cancel 多为横滑翻页/手势被系统接管，不是用户
                // 在浏览歌词：不起 3 秒暂停误伤回页跟随
                is DragInteraction.Cancel -> {
                    center.fingerDown = false
                    center.fingerDownAtMs = 0L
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
                itemSpacingState = itemSpacingState,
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
private const val LANDING_TOLERANCE_PX = 2f
private const val LANDING_RECHECK_DELAY_MS = 120L
private const val MAX_LANDING_RECHECKS = 3

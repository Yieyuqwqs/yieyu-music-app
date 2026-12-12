package com.yieyu.core.ui

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 歌词自动跟随 + 当前行居中的唯一实现（全屏沉浸歌词与播放页歌词窗共用）。
 *
 * 旧实现两处各写一份且都对不准：
 * - 歌词窗滚到「上一行顶对齐」，当前行落点 = 上一行高度（带译文/换行时
 *   直接掉出 78dp 窗口），从未真正居中；
 * - 全屏按列表视口中心居中，但视口在顶栏下方，视口中心比屏幕中心低
 *   半个顶栏；180dp 上下内边距又小于半个视口，首/末几行被滚动范围
 *   钳住、物理上到不了中心；校正只在换行瞬间读一次 layoutInfo，
 *   目标行不在可见区时读到的是滚动前的旧布局，译文展开（300ms）
 *   改了行高之后也没人再校正，于是越唱越偏。
 *
 * 这里的口径：
 * - 居中目标是调用方给的 [desiredCenterPx]（全屏 = 屏幕正中心换算到
 *   列表坐标，歌词窗 = 窗口中心），以可见项实际 offset/size 算 delta；
 * - 上下内边距由 [lyricContentPaddingPx] 给足，首/末行也能滚到中心；
 * - 目标不在可见区先粗落点，等它真的进布局（snapshotFlow）再精确校正；
 * - 动画校正是**闭环**的：逐帧重测 delta 再走剩余进度的一份，
 *   译文/音译展开、上一行收缩在动画期间改的行高被当场吸收，
 *   落点即居中，不再靠动画结束后反向补滚（旧开环 animateScrollBy
 *   按动画开始时的行高定死总位移，落点偏出一截，380ms 后复查
 *   又用整段时长往回滚——真机上就是每行「跳到当前行又下去」）；
 * - 自然唱到下一行时只许单向推进（内容上移）：渲染展开/行高变化
 *   把当前行推偏也绝不反向滚回去校正，不强制、不回跳，落点差
 *   由下一行推进自然吸收；seek/切歌/手动恢复才允许双向定位；
 * - 手动滚动暂停跟随，计时从**滚动停稳**（含惯性）起算 3 秒再恢复
 *   自动居中（无回位按钮，跟随自己回来）。
 */

/** 当前行中心距目标中心的偏差（px，正 = 当前行偏下，需要向上滚） */
fun lyricCenterDeltaPx(itemOffsetPx: Int, itemSizePx: Int, desiredCenterPx: Float): Float =
    itemOffsetPx + itemSizePx / 2f - desiredCenterPx

/**
 * 屏幕正中心换算到列表坐标：[rootHeightPx] 是窗口根布局高，
 * [listTopInRootPx] 是列表顶在根布局中的位置。量不到（根高为 0）时
 * 退回视口中心；结果钳在视口内，避免目标落到列表外永远滚不到。
 */
fun lyricScreenCenterInListPx(
    rootHeightPx: Int,
    listTopInRootPx: Float,
    viewportPx: Float,
): Float {
    if (rootHeightPx <= 0 || viewportPx <= 0f) return viewportPx / 2f
    return (rootHeightPx / 2f - listTopInRootPx).coerceIn(0f, viewportPx)
}

/**
 * 当前行目标中心（列表坐标 px）：参照中心决定落点原点，
 * 基准决定偏移百分比的分母，两者正交、策略表分开算：
 * - 参照 APP_WINDOW = 应用窗口（屏幕）正中心换算到列表坐标，
 *   LYRIC_AREA = 歌词视口自身中心；
 * - 偏移 = [offsetPercent]% × 基准高（SCREEN = 窗口高，
 *   LYRIC_AREA = 视口高），正值下移；结果钳在视口内保证滚得到。
 * 量不到窗口高时 SCREEN 基准退回视口高，不让偏移凭空放大。
 */
fun lyricDesiredCenterPx(
    basis: LyricCenterBasis,
    reference: LyricCenterReference,
    offsetPercent: Float,
    viewportPx: Float,
    rootHeightPx: Int,
    listTopInRootPx: Float,
): Float {
    val referenceCenterPx = when (reference) {
        LyricCenterReference.APP_WINDOW ->
            lyricScreenCenterInListPx(rootHeightPx, listTopInRootPx, viewportPx)
        LyricCenterReference.LYRIC_AREA -> viewportPx / 2f
    }
    val basisHeightPx = when (basis) {
        LyricCenterBasis.SCREEN ->
            rootHeightPx.toFloat().takeIf { it > 0f } ?: viewportPx
        LyricCenterBasis.LYRIC_AREA -> viewportPx
    }
    val offsetPx = offsetPercent.coerceIn(-50f, 50f) / 100f * basisHeightPx
    return (referenceCenterPx + offsetPx).coerceIn(0f, viewportPx)
}

/**
 * 播放页歌词窗的目标中心：窗本身就是参照（窗口中心），
 * 偏移按窗口高百分比平移——屏幕基准/参照只管全屏沉浸歌词，
 * 否则默认设置会把歌词窗当前行顶到窗底。
 */
fun lyricWindowCenterPx(viewportPx: Float, offsetPercent: Float): Float =
    (viewportPx / 2f + offsetPercent.coerceIn(-50f, 50f) / 100f * viewportPx)
        .coerceIn(0f, viewportPx)

/**
 * 让首/末行也能居中的上下内边距：首行中心最小只能到
 * padding + 行高/2，末行同理，所以 padding 至少要盖住
 * max(目标中心, 视口 - 目标中心)，否则两端被滚动范围钳住。
 */
fun lyricContentPaddingPx(viewportPx: Float, desiredCenterPx: Float): Float =
    max(desiredCenterPx, viewportPx - desiredCenterPx).coerceAtLeast(0f)

/** 歌词行下标 → LazyColumn 下标（前奏呼吸点占一个 item 时整体后移） */
fun lyricLazyIndex(activeIndex: Int, hasPreludeItem: Boolean): Int =
    if (activeIndex < 0) 0 else activeIndex + if (hasPreludeItem) 1 else 0

/**
 * 闭环校正的单帧步长：本帧走掉「剩余进度」里新推进的那一份
 * 剩余偏差。偏差每帧重测，行高在动画中途变化只改变下一步长，
 * 不改变落点；progress 到 1 时步长 = 全部剩余偏差，精确落稳。
 */
fun lyricCorrectionStepPx(
    deltaPx: Float,
    previousProgress: Float,
    progress: Float,
): Float {
    val remaining = 1f - previousProgress
    val fraction = when {
        remaining <= 0f -> 1f
        else -> ((progress - previousProgress) / remaining).coerceIn(0f, 1f)
    }
    return deltaPx * fraction
}

/** 自然推进单向钳制：只许内容上移（正 delta），反向校正一律不走 */
fun lyricFollowScrollPx(deltaPx: Float, forwardOnly: Boolean): Float =
    when {
        forwardOnly -> deltaPx.coerceAtLeast(0f)
        else -> deltaPx
    }

/**
 * 临界阻尼弹簧单步（解析解）：误差 e=当前行距中心偏差，
 * velocity=内容滚动速度（px/s，正=上移）。每句不再重启一段
 * FastOutSlowIn 补间（起步猛、尾巴拖、换行打断又从零加速，
 * 真机就是僵硬一跳一停），速度跨句保留、连续跟随；
 * 初速钳在不过冲界内，误差单调收敛到 0——每句落屏幕中心，
 * 不越过中心再弹回来，也不再把偏上残差钳死攒到后面整段跳。
 * 返回 (本帧滚动量, 新速度)。
 */
fun lyricSpringStepPx(
    deltaPx: Float,
    velocityPxPerSec: Float,
    dtSec: Float,
    omega: Float,
): Pair<Float, Float> {
    val dt = dtSec.coerceIn(0f, 0.05f)
    val w = omega.coerceAtLeast(0.1f)
    // e 的变化率 = -滚动速度；钳初速保证不过冲（e 与 e' 同号侧）
    val eDot0 = (-velocityPxPerSec).let { raw ->
        when {
            deltaPx > 0f -> raw.coerceAtLeast(-w * deltaPx)
            deltaPx < 0f -> raw.coerceAtMost(-w * deltaPx)
            else -> 0f
        }
    }
    val decay = exp(-w * dt)
    val coeff = eDot0 + w * deltaPx
    val nextDelta = (deltaPx + coeff * dt) * decay
    val nextEDot = (eDot0 - w * coeff * dt) * decay
    return (deltaPx - nextDelta) to -nextEDot
}

/** 跟随时长设置 → 弹簧角频率：600ms 约 0.55s 落稳，长短手感同向 */
fun lyricSpringOmega(scrollDurationMs: Int): Float =
    (5200f / scrollDurationMs.coerceAtLeast(100)).coerceIn(3.5f, 30f)

/**
 * 目标行不在可见区时的偏差估算：以最近可见行中心为锚，
 * 按行距 × 估算行高外推。粗落点也走同一弹簧连续滚入，
 * 不再 animateScrollToItem 一段 + 校正一段的二段僵硬动画。
 */
fun lyricEstimatedDeltaPx(
    targetIndex: Int,
    anchorIndex: Int,
    anchorOffsetPx: Int,
    anchorSizePx: Int,
    estimatedItemPx: Float,
    desiredCenterPx: Float,
): Float = anchorOffsetPx + anchorSizePx / 2f +
    (targetIndex - anchorIndex) * estimatedItemPx - desiredCenterPx

/** 是否自然唱到下一行（相邻推进）；seek/切歌/回退不算，允许双向定位 */
fun lyricNaturalAdvance(previousActiveIndex: Int, activeIndex: Int): Boolean =
    activeIndex == previousActiveIndex + 1

/**
 * 本次居中是否只许单向推进：只有自然唱到下一行才单向（不回跳）；
 * 同一行内几何/设置变化（翻页长高、改居中参照/偏移、测量修正）
 * 必须双向重居中——目标中心是用户刚改的，当前行在新目标上方时
 * 反向校正被钳死就永远回不了中心，设置看起来完全无效。
 * 首跟随、手动浏览恢复、seek/切歌同样双向定位。
 * [previousActiveIndex] 必须是上一次**已居中**的行（失败不提交，
 * 见调用方）：上一行没居中成功，下一行就不是「自然推进」，
 * 双向定位自愈，不把残差一路攒下去。
 */
fun lyricForwardOnly(
    firstFollowDone: Boolean,
    userBrowsing: Boolean,
    previousActiveIndex: Int,
    activeIndex: Int,
): Boolean = firstFollowDone && !userBrowsing &&
    lyricNaturalAdvance(previousActiveIndex, activeIndex)

/**
 * 粗落点行高估算：优先用当前可见行的实际高度中位数（带译文/音译/
 * 间奏槽位的真实行高），量不到才用调用方给的固定估算。旧实现恒用
 * 固定值（歌词窗 36dp vs 实际可达 90dp+），粗落点先跳偏几十 dp，
 * 再用整段动画时长慢慢漂回中心。
 */
fun lyricEstimatedItemPx(visibleItemSizesPx: List<Int>, fallbackPx: Float): Float {
    val sorted = visibleItemSizesPx.filter { it > 0 }.sorted()
    return when {
        sorted.isEmpty() -> fallbackPx
        else -> sorted[sorted.size / 2].toFloat()
    }
}

/** 粗落点 scrollOffset：让估算行高下的行中心落在目标中心 */
fun lyricCoarseScrollOffsetPx(
    desiredCenterPx: Float,
    estimatedItemPx: Float,
    contentPaddingPx: Float,
): Int = -(desiredCenterPx - estimatedItemPx / 2f - contentPaddingPx).roundToInt()

/**
 * 复查补正的时长：按残差占一行高度的比例缩放整段跟随时长，
 * 小残差快速落稳（下限 120ms 不生硬），大残差才用满时长。
 * 旧实现残差 3px 也滚满 600ms，看起来就是居中后又慢慢漂走。
 */
fun lyricCorrectionDurationMs(
    residualPx: Float,
    estimatedItemPx: Float,
    fullDurationMs: Int,
): Int {
    if (fullDurationMs <= 0) return 0
    val ratio = abs(residualPx) / estimatedItemPx.coerceAtLeast(1f)
    return (fullDurationMs * ratio).roundToInt()
        .coerceIn(minOf(MIN_CORRECTION_DURATION_MS, fullDurationMs), fullDurationMs)
}

class LyricFollowState internal constructor(val listState: LazyListState) {
    var fingerDown by mutableStateOf(false)
        internal set
    var userBrowsing by mutableStateOf(false)
        internal set

    internal var followPausedUntil by mutableLongStateOf(0L)
    internal var programmaticScroll by mutableStateOf(false)
    internal var scrollInProgress by mutableStateOf(false)
    internal var firstFollowDone = false
    // 弹簧滚动速度跨句保留：换行打断动画时不从零加速
    internal var springVelocityPxPerSec = 0f
    internal var previousActiveIndex = Int.MIN_VALUE

    // 程序滚动刚结束的宽限期：isScrollInProgress 的快照可能晚于
    // programmaticScroll 复位送达，别把程序滚动的收尾误判成手动滚动
    internal var programmaticGraceUntilMs = 0L

    /** 手动滚动中（手指按住或惯性滑动）：模糊半径临时收敛用 */
    val manualScrolling: Boolean
        get() = fingerDown ||
            (scrollInProgress && !programmaticScroll &&
                System.currentTimeMillis() > programmaticGraceUntilMs)

    /** 程序跟随滚动中：模糊半径直接落档用 */
    val programmaticScrolling: Boolean
        get() = scrollInProgress && programmaticScroll

    /** 当前行距目标中心的偏差；不在可见区返回 null */
    fun currentDeltaPx(targetIndex: Int, desiredCenterPx: Float): Float? {
        val item = listState.layoutInfo.visibleItemsInfo
            .firstOrNull { it.index == targetIndex } ?: return null
        return lyricCenterDeltaPx(item.offset, item.size, desiredCenterPx)
    }

    /**
     * 把 [targetIndex] 滚到 [desiredCenterPx]。不在可见区先粗落点
     * （估算行高），等它进布局再按实际 offset 精确校正——旧实现
     * 粗落点后立刻读 layoutInfo，读到的还是滚动前的旧布局，
     * 校正被静默跳过。返回是否已居中（容差内）。
     */
    internal suspend fun center(
        targetIndex: Int,
        desiredCenterPx: Float,
        contentPaddingPx: Float,
        estimatedItemPx: Float,
        animate: Boolean,
        tolerancePx: Float,
        scrollDurationMs: Int = DEFAULT_SCROLL_DURATION_MS,
        forwardOnly: Boolean = false,
    ): Boolean {
        if (targetIndex < 0) return false
        val total = listState.layoutInfo.totalItemsCount
        if (total > 0 && targetIndex >= total) return false
        programmaticScroll = true
        try {
            when {
                animate -> animateCenter(
                    targetIndex,
                    desiredCenterPx,
                    estimatedItemPx,
                    scrollDurationMs,
                    forwardOnly,
                )
                else -> {
                    if (currentDeltaPx(targetIndex, desiredCenterPx) == null) {
                        val visible = listState.layoutInfo.visibleItemsInfo
                        val estimatePx = lyricEstimatedItemPx(
                            visible.map { it.size },
                            estimatedItemPx,
                        )
                        listState.scrollToItem(
                            targetIndex,
                            lyricCoarseScrollOffsetPx(
                                desiredCenterPx,
                                estimatePx,
                                contentPaddingPx,
                            ),
                        )
                        withTimeoutOrNull(LAYOUT_SETTLE_TIMEOUT_MS) {
                            snapshotFlow {
                                currentDeltaPx(targetIndex, desiredCenterPx) != null
                            }.first { it }
                        }
                        withFrameNanos { }
                    }
                    val delta = currentDeltaPx(targetIndex, desiredCenterPx)
                        ?: return false
                    if (abs(delta) > 1f) {
                        listState.scrollBy(lyricFollowScrollPx(delta, forwardOnly))
                    }
                    springVelocityPxPerSec = 0f
                }
            }
            val rest = currentDeltaPx(targetIndex, desiredCenterPx)
            return rest != null && abs(rest) <= tolerancePx
        } finally {
            programmaticScroll = false
            programmaticGraceUntilMs = System.currentTimeMillis() + PROGRAMMATIC_GRACE_MS
        }
    }

    /**
     * 弹簧连续居中：单次 scroll 变更内逐帧重测偏差（目标不在
     * 可见区时按最近可见行外推，滚入后自动切实测），临界阻尼
     * 解析步进、速度跨句保留。译文/行高变化被重测吸收；
     * 误差单调收敛到中心不过冲，每句都落中心、不攒残差整段跳。
     * 用户拖拽以更高优先级抢占 scroll 变更时本协程被取消，
     * 速度保留供下一次跟随续接（手指按下时调用方不会进来）。
     */
    private suspend fun animateCenter(
        targetIndex: Int,
        desiredCenterPx: Float,
        estimatedItemPx: Float,
        scrollDurationMs: Int,
        forwardOnly: Boolean,
    ) {
        val omega = lyricSpringOmega(scrollDurationMs)
        var lastFrameNanos = withFrameNanos { it }
        var elapsedMs = 0f
        // 上限防目标永远量不到时空转；正常 600ms 设置约 0.55s 落稳
        val capMs = (scrollDurationMs.coerceAtLeast(100) * 4f).coerceAtLeast(1200f)
        listState.scroll {
            while (elapsedMs < capMs) {
                val frameNanos = withFrameNanos { it }
                val dtSec = ((frameNanos - lastFrameNanos) / 1_000_000_000f)
                    .coerceIn(0.001f, 0.05f)
                lastFrameNanos = frameNanos
                elapsedMs += dtSec * 1000f
                val visible = listState.layoutInfo.visibleItemsInfo
                val delta = currentDeltaPx(targetIndex, desiredCenterPx)
                    ?: visible.minByOrNull { abs(it.index - targetIndex) }?.let { anchor ->
                        lyricEstimatedDeltaPx(
                            targetIndex = targetIndex,
                            anchorIndex = anchor.index,
                            anchorOffsetPx = anchor.offset,
                            anchorSizePx = anchor.size,
                            estimatedItemPx = lyricEstimatedItemPx(
                                visible.map { it.size },
                                estimatedItemPx,
                            ),
                            desiredCenterPx = desiredCenterPx,
                        )
                    } ?: break
                when {
                    abs(delta) <= 0.5f &&
                        abs(springVelocityPxPerSec) <= 12f -> {
                        scrollBy(lyricFollowScrollPx(delta, forwardOnly))
                        springVelocityPxPerSec = 0f
                        break
                    }
                    // 自然推进只许单向：当前行已偏上就不反向抢滚
                    // 回中心（不回跳口径，弹簧分支同非动画分支），
                    // 残差由下一行推进自然吸收，立即收口不空转
                    forwardOnly && delta < -0.5f -> break
                    else -> {
                        val (step, velocity) = lyricSpringStepPx(
                            delta,
                            springVelocityPxPerSec,
                            dtSec,
                            omega,
                        )
                        scrollBy(lyricFollowScrollPx(step, forwardOnly))
                        springVelocityPxPerSec = velocity
                    }
                }
            }
        }
    }
}

/**
 * 记住一份跟随状态并挂上全部跟随逻辑。调用方只负责：
 * 给当前行/目标下标、视口与目标中心（px）、内容内边距，并把
 * [LyricFollowState.listState] 交给 LazyColumn。
 */
@Composable
fun rememberLyricFollowState(
    linesKey: Any?,
    activeIndex: Int,
    targetIndex: Int,
    viewportPx: Float,
    desiredCenterPx: Float,
    contentPaddingPx: Float,
    estimatedItemPx: Float,
    centerTolerancePx: Float,
    animationEnabled: Boolean,
    /** 跟随滚动动画时长（设置 lyricScrollDurationMs）；错落延迟在行级实现 */
    scrollDurationMs: Int = DEFAULT_SCROLL_DURATION_MS,
): LyricFollowState {
    val follow = key(linesKey) {
        val listState = rememberLazyListState(
            initialFirstVisibleItemIndex = targetIndex.coerceAtLeast(0),
        )
        remember { LyricFollowState(listState) }
    }
    val listState = follow.listState

    // 滚动状态：手动滚动标记浏览中；停稳（含惯性结束）才起恢复计时
    LaunchedEffect(follow, linesKey) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            val wasScrolling = follow.scrollInProgress
            follow.scrollInProgress = scrolling
            val manual = !follow.programmaticScroll &&
                System.currentTimeMillis() > follow.programmaticGraceUntilMs
            if (scrolling && manual) follow.userBrowsing = true
            if (!scrolling && wasScrolling && manual && follow.userBrowsing) {
                follow.followPausedUntil =
                    System.currentTimeMillis() + MANUAL_SCROLL_PAUSE_MS
            }
        }
    }
    // 手指按住绝不抢滚动；停手起计时（惯性停稳时上面的收集器会顺延）
    LaunchedEffect(follow, linesKey) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    follow.fingerDown = true
                    follow.userBrowsing = true
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    follow.fingerDown = false
                    follow.followPausedUntil =
                        System.currentTimeMillis() + MANUAL_SCROLL_PAUSE_MS
                }
                else -> Unit
            }
        }
    }

    // fingerDown 看门狗：横滑分页时父级消费手势，DragInteraction 的
    // Stop/Cancel 偶尔送不到，fingerDown 卡死为 true 后跟随 effect
    // 永远早退、当前行一路唱到屏幕最底下也不居中（真机贴底）。
    // 按住超过手动暂停时长且列表没在滚，判定为卡死状态自愈清掉；
    // 真在拖动（isScrollInProgress）不打扰。清掉后 effect 以
    // fingerDown 为 key 自动重跑居中。
    LaunchedEffect(follow, linesKey, follow.fingerDown) {
        follow.fingerDown.takeIf { it } ?: return@LaunchedEffect
        delay(MANUAL_SCROLL_PAUSE_MS)
        follow.fingerDown = follow.fingerDown && listState.isScrollInProgress
    }

    // 几何（视口/目标中心）先去抖再触发跟随：翻页时底部控制区
    // 高度收缩动画让视口逐帧变化，旧实现把几何直接放进跟随
    // effect 的 key，240ms 收缩里跟随被取消重启十几次、每次都
    // 从头走整段动画，落页后歌词还在上下追。去抖后几何只在
    // 稳定后触发一次同行校正；换行触发时读最新几何值居中。
    val geometry = viewportPx.roundToInt() to desiredCenterPx.roundToInt()
    var settledGeometry by remember(linesKey) { mutableStateOf(geometry) }
    LaunchedEffect(linesKey, geometry) {
        delay(GEOMETRY_SETTLE_MS)
        settledGeometry = geometry
    }
    val latestDesiredCenterPx by rememberUpdatedState(desiredCenterPx)
    val latestContentPaddingPx by rememberUpdatedState(contentPaddingPx)

    LaunchedEffect(
        linesKey,
        activeIndex,
        targetIndex,
        follow.followPausedUntil,
        follow.fingerDown,
        settledGeometry,
    ) {
        if (targetIndex < 0 || follow.fingerDown) return@LaunchedEffect
        val waitMs = follow.followPausedUntil - System.currentTimeMillis()
        if (waitMs > 0) delay(waitMs)
        if (follow.fingerDown) return@LaunchedEffect
        // 惯性还没停稳就别抢：等它停下再居中
        if (listState.isScrollInProgress && !follow.programmaticScroll) {
            withTimeoutOrNull(FLING_SETTLE_TIMEOUT_MS) {
                snapshotFlow { listState.isScrollInProgress }.first { !it }
            }
            if (follow.fingerDown) return@LaunchedEffect
        }
        // 只有自然唱到下一行才单向不回跳；同行几何/设置变化、
        // 手动浏览恢复都双向重居中（见 lyricForwardOnly）
        val forwardOnly = lyricForwardOnly(
            firstFollowDone = follow.firstFollowDone,
            userBrowsing = follow.userBrowsing,
            previousActiveIndex = follow.previousActiveIndex,
            activeIndex = activeIndex,
        )
        val animate = animationEnabled && follow.firstFollowDone
        // 自愈重试：一次居中没落进容差（目标刚进布局/测量刚更新/
        // 弹簧时长上限先到）就在同一句内以同一弹簧连续补正，
        // 速度跨尝试保留、丝滑不跳；不再把大残差留给下一行，
        // 那正是当前行一路偏到屏幕最底下也不回中心的样子。
        var centered = false
        repeat(CENTER_ATTEMPTS) {
            centered = centered || follow.center(
                targetIndex = targetIndex,
                desiredCenterPx = latestDesiredCenterPx,
                contentPaddingPx = latestContentPaddingPx,
                estimatedItemPx = estimatedItemPx,
                animate = animate,
                tolerancePx = centerTolerancePx,
                scrollDurationMs = scrollDurationMs,
                forwardOnly = forwardOnly,
            )
        }
        // 状态在居中**成功之后**才提交：中途被取消（几何变化/
        // 手指按下/换行）或没落进容差时 previousActiveIndex 保持
        // 旧值——下一行不再算自然推进、双向定位自愈；提前提交
        // 会让失败的残差被单向钳制一路攒下去、当前行回不了中心
        follow.previousActiveIndex =
            activeIndex.takeIf { centered } ?: follow.previousActiveIndex
        follow.firstFollowDone = true
        if (centered) follow.userBrowsing = false
        // 不再事后复查补滚：那正是「跳上来渲染完又跳下去」的第二段。
        // 行高已稳定化（译文/音译/间奏槽位恒高），残差留给下一行
        // 自然推进吸收，单向不回跳。
    }
    return follow
}

private const val DEFAULT_SCROLL_DURATION_MS = 380
private const val MIN_CORRECTION_DURATION_MS = 120
private const val MANUAL_SCROLL_PAUSE_MS = 3_000L
private const val PROGRAMMATIC_GRACE_MS = 300L
private const val LAYOUT_SETTLE_TIMEOUT_MS = 600L
private const val FLING_SETTLE_TIMEOUT_MS = 4_000L
private const val CENTER_ATTEMPTS = 3

/**
 * 几何去抖：逐帧变化会不断重置计时，所以只需盖住帧间隔——
 * 翻页收缩动画全程不触发，稳定后 90ms 只校正一次；
 * 旋转/首测这类单次几何变化也只晚 90ms 校正，不拖沓。
 */
private const val GEOMETRY_SETTLE_MS = 90L

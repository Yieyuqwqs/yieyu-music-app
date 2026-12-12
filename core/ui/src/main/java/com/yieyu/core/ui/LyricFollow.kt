package com.yieyu.core.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yieyu.core.domain.model.LyricCenterBasis
import com.yieyu.core.domain.model.LyricCenterReference
import kotlin.math.abs
import kotlin.math.max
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
 * - 换行后等译文/音译展开稳定再复查一次，偏了顺滑补正；
 * - 手动滚动暂停跟随，计时从**滚动停稳**（含惯性）起算 3 秒再恢复，
 *   期间出现「回到当前行」按钮，点按立即居中并恢复跟随。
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

/** 偏差超过阈值（或当前行根本不在可见区）才算「没居中」 */
fun lyricOffCenter(deltaPx: Float?, thresholdPx: Float): Boolean =
    deltaPx == null || abs(deltaPx) > thresholdPx

class LyricFollowState internal constructor(val listState: LazyListState) {
    var fingerDown by mutableStateOf(false)
        internal set
    var userBrowsing by mutableStateOf(false)
        internal set
    var offCenter by mutableStateOf(false)
        internal set

    internal var followPausedUntil by mutableLongStateOf(0L)
    internal var returnTick by mutableIntStateOf(0)
    internal var programmaticScroll by mutableStateOf(false)
    internal var scrollInProgress by mutableStateOf(false)
    internal var firstFollowDone = false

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

    /** 手动滚离当前行时才出现回位按钮，自动跟随中不闪 */
    val showReturnButton: Boolean
        get() = userBrowsing && offCenter && !programmaticScroll

    /**
     * 点「回到当前行」：清暂停立即居中并恢复跟随。
     * 顺手清 fingerDown——万一拖拽 Stop/Cancel 丢了（被父级手势
     * 吞掉等），跟随不能就此永久停摆，显式点按就是用户意图。
     */
    fun requestReturn() {
        fingerDown = false
        followPausedUntil = 0L
        userBrowsing = false
        returnTick++
    }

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
    ): Boolean {
        if (targetIndex < 0) return false
        val total = listState.layoutInfo.totalItemsCount
        if (total > 0 && targetIndex >= total) return false
        programmaticScroll = true
        try {
            if (currentDeltaPx(targetIndex, desiredCenterPx) == null) {
                // scrollOffset 口径：-(目标中心 - 行高/2 - 顶部内边距)
                listState.scrollToItem(
                    targetIndex,
                    scrollOffset = -(
                        desiredCenterPx - estimatedItemPx / 2f - contentPaddingPx
                        ).roundToInt(),
                )
                withTimeoutOrNull(LAYOUT_SETTLE_TIMEOUT_MS) {
                    snapshotFlow { currentDeltaPx(targetIndex, desiredCenterPx) != null }
                        .first { it }
                }
                withFrameNanos { }
            }
            val delta = currentDeltaPx(targetIndex, desiredCenterPx) ?: return false
            if (abs(delta) > 1f) {
                if (animate) {
                    listState.animateScrollBy(delta, tween(durationMillis = scrollDurationMs.coerceAtLeast(0)))
                } else {
                    listState.scrollBy(delta)
                    withFrameNanos { }
                    // 落点后行高可能已变（译文展开/间奏点），再微校一次
                    currentDeltaPx(targetIndex, desiredCenterPx)?.let { rest ->
                        if (abs(rest) > 1f) listState.scrollBy(rest)
                    }
                }
            }
            val rest = currentDeltaPx(targetIndex, desiredCenterPx)
            return rest != null && abs(rest) <= tolerancePx
        } finally {
            programmaticScroll = false
            programmaticGraceUntilMs = System.currentTimeMillis() + PROGRAMMATIC_GRACE_MS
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
    offCenterThresholdPx: Float,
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
    // 当前行是否偏离中心（按钮显隐）：滚动中逐帧由快照驱动
    LaunchedEffect(follow, linesKey, targetIndex, desiredCenterPx.roundToInt()) {
        snapshotFlow { follow.currentDeltaPx(targetIndex, desiredCenterPx) }
            .collect { delta ->
                follow.offCenter = lyricOffCenter(delta, offCenterThresholdPx)
            }
    }

    LaunchedEffect(
        linesKey,
        activeIndex,
        targetIndex,
        follow.followPausedUntil,
        follow.fingerDown,
        follow.returnTick,
        viewportPx.roundToInt(),
        desiredCenterPx.roundToInt(),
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
        val animate = animationEnabled && follow.firstFollowDone
        val centered = follow.center(
            targetIndex = targetIndex,
            desiredCenterPx = desiredCenterPx,
            contentPaddingPx = contentPaddingPx,
            estimatedItemPx = estimatedItemPx,
            animate = animate,
            tolerancePx = offCenterThresholdPx,
            scrollDurationMs = scrollDurationMs,
        )
        follow.firstFollowDone = true
        if (centered) follow.userBrowsing = false
        // 译文/音译展开（300ms）与间奏点会改当前行高度，中心随之漂移；
        // 等展开稳定复查一次，偏了顺滑补正，而不是等下一行才对齐
        delay(EXPANSION_SETTLE_MS)
        if (follow.fingerDown) return@LaunchedEffect
        val rest = follow.currentDeltaPx(targetIndex, desiredCenterPx)
        if (rest != null && abs(rest) > 2f) {
            val recentered = follow.center(
                targetIndex = targetIndex,
                desiredCenterPx = desiredCenterPx,
                contentPaddingPx = contentPaddingPx,
                estimatedItemPx = estimatedItemPx,
                animate = animationEnabled,
                tolerancePx = offCenterThresholdPx,
                scrollDurationMs = scrollDurationMs,
            )
            if (recentered) follow.userBrowsing = false
        }
    }
    return follow
}

/**
 * 「回到当前行」悬浮按钮：手动滚离当前行时出现，点按把当前行
 * 滚回目标中心并恢复自动跟随。玻璃胶囊 + 准星，不占布局。
 */
@Composable
fun ReturnToCurrentLineButton(
    visible: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val tokens = LocalYieYuTokens.current
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)) + slideInVertically(tween(180)) { it / 2 },
        exit = fadeOut(tween(150)) + slideOutVertically(tween(150)) { it / 2 },
        modifier = modifier,
    ) {
        GlassSurface(
            shape = YieYuShapes.pill,
            modifier = Modifier
                .semantics { contentDescription = "回到当前行" }
                .highlightClickable(shape = YieYuShapes.pill, onClick = onClick),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(
                    horizontal = if (compact) 10.dp else 14.dp,
                    vertical = if (compact) 6.dp else 9.dp,
                ),
            ) {
                val accent = tokens.accent
                Canvas(Modifier.size(if (compact) 14.dp else 16.dp)) {
                    val center = Offset(size.width / 2f, size.height / 2f)
                    drawCircle(
                        color = accent,
                        radius = size.minDimension / 2f - 1.dp.toPx(),
                        center = center,
                        style = Stroke(width = 1.6.dp.toPx()),
                    )
                    drawCircle(color = accent, radius = 2.dp.toPx(), center = center)
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    text = if (compact) "当前行" else "回到当前行",
                    fontSize = if (compact) 12.sp else 13.sp,
                    color = tokens.onBackground,
                )
            }
        }
    }
}

private const val DEFAULT_SCROLL_DURATION_MS = 380
private const val MANUAL_SCROLL_PAUSE_MS = 3_000L
private const val PROGRAMMATIC_GRACE_MS = 300L
private const val LAYOUT_SETTLE_TIMEOUT_MS = 600L
private const val FLING_SETTLE_TIMEOUT_MS = 4_000L
private const val EXPANSION_SETTLE_MS = 380L

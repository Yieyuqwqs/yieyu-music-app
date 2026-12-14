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
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntOffset
import com.yieyu.core.domain.lyric.LYRIC_RIPPLE_MAX_STEPS
import com.yieyu.core.domain.lyric.lyricAnchorOffsetPx
import com.yieyu.core.domain.lyric.lyricBrowseReturnCompensationPx
import com.yieyu.core.domain.lyric.lyricCenterInBlockPx
import com.yieyu.core.domain.lyric.lyricLineTopsPx
import com.yieyu.core.domain.lyric.lyricResidualAfterFollowPx
import com.yieyu.core.domain.lyric.lyricRippleDelayMs
import com.yieyu.core.domain.model.LyricCenterBasis
import com.yieyu.core.domain.model.LyricCenterReference
import com.yieyu.core.domain.model.LyricEffects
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
 * 锚点法没有滚动坐标系：按每行实测高累加 tops[]，整列偏移 =
 * 锚点 - (跟随行顶 + 对齐点块内偏移)，对齐点默认原文行中心
 * （行内容经 originalCenterModifier 上报原文子块中心，整块中心
 * 为设置选项），每行目标 = tops[i] + 偏移，落点由构造保证。
 *
 * 视觉连续性不变量（位置 = 目标 + 残差 + browse，三段运动各管一段）：
 * - 每行一个 Animatable 只动画残差：换行时残差初值 = 旧位置 -
 *   新目标，tween 回 0（ripple 延迟按距当前行递增封顶 5 步）；
 *   行 effect 键只认 followSlot，目标经 rememberUpdatedState 在
 *   布局阶段读取——行高实测/原文中心上报引起的目标修正只平移
 *   位置与终点，不重启 tween、不回跳；
 * - 手动浏览是叠加的 browse 偏移：拖拽 1:1 跟手、松手惯性衰减、
 *   停稳 3 秒后回位。回位先补偿 browse += 旧锚点偏移 - 新锚点
 *   偏移（跟随行追上最新当前行的差额），视觉位置纹丝不动，
 *   之后只剩 browse 一段 tween 回 0——单段运动，无回位按钮，
 *   不再是行列动画与 browse 回位叠加的双运动回跳。浏览期间
 *   跟随行冻结，歌词不在手指底下自己动。
 *
 * 只组合锚点附近一个窗口的行（半径按视口/行高估算），窗口外
 * 行高用估算值，入窗实测后 tops 自动修正、目标随之平移跟上。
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

/**
 * 锚点歌词列。槽位 0 是前奏呼吸点（[preludeContent]，高
 * [preludeHeightPx]），歌词行 i 在槽位 i+1；[activeIndex] 为
 * -1（前奏）时锚定前奏槽位，与旧 LazyColumn 口径一致。
 * 动效参数只读 [effects]（LyricEffects 唯一派生），不在列内
 * 再读 ThemeSettings 原始字段组合门控。
 *
 * [lineContent] 的 manualScrolling = 手指/惯性浏览中（浏览清晰
 * 与模糊保持用），programmaticScrolling = 跟随动画进行中
 * （模糊半径直接落档用），originalCenterModifier 挂到原文子块
 * 上上报其中心在行块内的偏移（原词关时挂实际渲染的首个行种，
 * 锚点对齐用户正在读的那行）。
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
    effects: LyricEffects,
    modifier: Modifier = Modifier,
    onManualScrollingChanged: (Boolean) -> Unit = {},
    preludeContent: @Composable () -> Unit,
    lineContent: @Composable (
        index: Int,
        manualScrolling: Boolean,
        programmaticScrolling: Boolean,
        originalCenterModifier: Modifier,
    ) -> Unit,
) {
    val slotCount = lineCount + 1
    val activeSlot = (activeIndex + 1).coerceIn(0, slotCount - 1)
    val scope = rememberCoroutineScope()

    // 行高实测表 + 原文中心上报表：入窗行回填，窗口外保持估算/未上报
    val heights = remember(linesKey, slotCount) {
        mutableStateListOf<Float>().apply {
            add(preludeHeightPx)
            repeat(lineCount) { add(estimatedLinePx) }
        }
    }
    val originalCenters = remember(linesKey, slotCount) {
        mutableStateListOf<Float?>().apply { repeat(slotCount) { add(null) } }
    }
    val tops = lyricLineTopsPx(heights, itemSpacingPx)

    // 跟随行：浏览暂停期间冻结，停稳回位时才追上最新当前行；
    // snapReturn 标记本次跟随更新走回位补偿（残差吸附、单段运动）
    var followSlot by remember(linesKey) { mutableIntStateOf(activeSlot) }
    var followPaused by remember(linesKey) { mutableStateOf(false) }
    var snapReturn by remember(linesKey) { mutableStateOf(false) }
    var browsing by remember(linesKey) { mutableStateOf(false) }
    var programmatic by remember(linesKey) { mutableStateOf(false) }
    // 首帧落位先吸附：行高从估算修正到实测的几帧不许滑入
    var placed by remember(linesKey) { mutableStateOf(false) }
    val browse = remember(linesKey) { Animatable(0f) }
    var returnJob by remember(linesKey) { mutableStateOf<Job?>(null) }

    fun centerInBlock(slot: Int): Float = lyricCenterInBlockPx(
        basis = effects.anchorBasis,
        blockHeightPx = heights[slot],
        originalCenterPx = originalCenters[slot],
    )

    val safeFollow = followSlot.coerceIn(0, slotCount - 1)
    val anchorOffset = lyricAnchorOffsetPx(
        anchorPx, tops[safeFollow], centerInBlock(safeFollow),
    )
    // browse 边界：首/末槽位对齐点最多拖到锚点，不许整列拖飞
    val minBrowse = anchorPx -
        (tops[slotCount - 1] + centerInBlock(slotCount - 1)) - anchorOffset
    val maxBrowse = anchorPx -
        (tops[0] + centerInBlock(0)) - anchorOffset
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
    val animateFollow = effects.animationEnabled && placed && !farJump &&
        !snapReturn && effects.scrollDurationMs > 0

    LaunchedEffect(linesKey) {
        delay(PLACED_DELAY_MS)
        placed = true
    }
    // 自然换行：清回位标记并追上当前行；回位时 followSlot 已由
    // 回位例程同步更新，这里同值不动作、标记保留到下一次自然换行
    LaunchedEffect(activeSlot, followPaused) {
        when {
            !followPaused && followSlot != activeSlot -> {
                snapReturn = false
                followSlot = activeSlot
            }
            else -> Unit
        }
    }
    LaunchedEffect(browsing) { onManualScrollingChanged(browsing) }
    LaunchedEffect(safeFollow, animateFollow) {
        when {
            animateFollow -> {
                programmatic = true
                delay(
                    effects.scrollDurationMs.toLong() +
                        lyricRippleDelayMs(
                            LYRIC_RIPPLE_MAX_STEPS,
                            effects.staggerDelayMs,
                            effects.staggerEnabled,
                        ),
                )
                programmatic = false
            }
            else -> programmatic = false
        }
    }

    val effectsState = rememberUpdatedState(effects)
    val browseBoundsState = rememberUpdatedState(minBrowse to maxBrowse)
    // 回位例程经 rememberUpdatedState 持有最新几何，手势回调只认它：
    // 补偿差额进 browse 后单段 tween 回 0（见文件头不变量）；
    // 补偿后距离超过一屏是远距离 seek，直接吸附不飞掠
    val returnToFollow by rememberUpdatedState<suspend () -> Unit> {
        val newAnchorOffset = lyricAnchorOffsetPx(
            anchorPx, tops[activeSlot], centerInBlock(activeSlot),
        )
        val compensated = browse.value +
            lyricBrowseReturnCompensationPx(anchorOffset, newAnchorOffset)
        snapReturn = true
        followPaused = false
        followSlot = activeSlot
        // 补偿值可能超出旧 browse 边界（新边界随锚点偏移同移，
        // 组合后 SideEffect 按新边界重挂）；先摘边界防 snapTo 钳制跳变
        browse.updateBounds(null, null)
        when {
            abs(compensated) > viewportPx -> browse.snapTo(0f)
            else -> {
                browse.snapTo(compensated)
                browse.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(
                        durationMillis = effects.scrollDurationMs.coerceAtLeast(0),
                        easing = FastOutSlowInEasing,
                    ),
                )
            }
        }
    }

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
                            returnToFollow()
                        }
                    },
                    onDragCancel = {
                        browsing = false
                        returnJob = scope.launch {
                            delay(MANUAL_PAUSE_MS)
                            returnToFollow()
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
                // 目标经 rememberUpdatedState 在布局阶段读：行高/锚点
                // 修正只平移位置与终点，残差 tween 不重启
                val targetState = rememberUpdatedState(targetY)
                val holder = remember(linesKey, slot) { LineMotionHolder() }
                // 每行一个 Animatable 只动画残差：换行瞬间残差 =
                // 旧位置 - 新目标（位置连续），回位/远跳/未落位吸附为 0
                val residual = remember(linesKey, slot, safeFollow) {
                    Animatable(
                        when {
                            holder.initialized && animateFollow ->
                                lyricResidualAfterFollowPx(
                                    holder.positionPx(), targetY,
                                )
                            else -> 0f
                        },
                    ).also {
                        holder.residual = it
                        holder.initialized = true
                    }
                }
                SideEffect { holder.targetPx = targetY }
                // effect 键只认 followSlot：修正不重启，参数读最新值
                LaunchedEffect(safeFollow) {
                    val current = holder.residual ?: return@LaunchedEffect
                    when {
                        current.value != 0f -> {
                            delay(
                                lyricRippleDelayMs(
                                    distance = slot - safeFollow,
                                    staggerDelayMs =
                                        effectsState.value.staggerDelayMs,
                                    enabled = effectsState.value.staggerEnabled,
                                ),
                            )
                            current.animateTo(
                                targetValue = 0f,
                                animationSpec = tween(
                                    durationMillis =
                                        effectsState.value.scrollDurationMs,
                                    easing = FastOutSlowInEasing,
                                ),
                            )
                        }
                        else -> Unit
                    }
                }
                // 原文中心上报：原文子块与槽位同坐标系差值，
                // browse/残差位移两者同移、差值恒定；焦点缩放是
                // 绘制变换不进布局坐标，上报的是未缩放几何
                val originalCenterModifier = Modifier.onGloballyPositioned { coords ->
                    holder.slotCoordinates?.let { slotCoords ->
                        val center = coords.positionInRoot().y -
                            slotCoords.positionInRoot().y +
                            coords.size.height / 2f
                        val reported = originalCenters[slot]
                        when {
                            reported == null || abs(reported - center) > 0.5f ->
                                originalCenters[slot] = center
                            else -> Unit
                        }
                    }
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .onGloballyPositioned { holder.slotCoordinates = it }
                        .onSizeChanged { size ->
                            val measured = size.height.toFloat()
                            when {
                                abs(heights[slot] - measured) > 0.5f ->
                                    heights[slot] = measured
                                else -> Unit
                            }
                        }
                        .offset {
                            // browse/残差/目标只在布局阶段叠加：拖拽逐帧
                            // 不重组、不重启每行 effect，手指 1:1 跟手；
                            // offset 让点按与语义 bounds 都跟随行位置
                            IntOffset(
                                0,
                                (targetState.value + residual.value + browse.value)
                                    .roundToInt(),
                            )
                        },
                ) {
                    when {
                        slot == 0 -> preludeContent()
                        else -> lineContent(
                            slot - 1, browsing, programmatic,
                            originalCenterModifier,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 每行运动状态持有者（非快照状态，组合期读写不触发重组）：
 * 上一目标 + 当前残差 Animatable + 槽位布局坐标。
 * 换行组合瞬间读旧位置算残差初值，读残差值不订阅快照，
 * 动画逐帧不重组行内容。
 */
private class LineMotionHolder {
    var initialized: Boolean = false
    var targetPx: Float = 0f
    var residual: Animatable<Float, *>? = null
    var slotCoordinates: LayoutCoordinates? = null

    fun positionPx(): Float = targetPx + Snapshot.withoutReadObservation {
        residual?.value ?: 0f
    }
}

private const val MANUAL_PAUSE_MS = 3_000L
private const val PLACED_DELAY_MS = 80L

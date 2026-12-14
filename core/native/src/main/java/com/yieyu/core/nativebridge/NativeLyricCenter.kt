package com.yieyu.core.nativebridge

import com.yieyu.core.domain.model.LyricCenterBasis
import com.yieyu.core.domain.model.LyricCenterReference

/**
 * 歌词居中纯数学的 JNI 出口（C++ 本体：lyric_center.h）。
 *
 * 夜雨拍板：居中/弹簧用 C++ 纯数学算。Kotlin 侧只读布局、执行滚动，
 * 目标中心/偏差/弹簧步进/落稳/手动暂停判定全部在这里算。
 * so 不可用时 [isAvailable]=false，调用方走精确吸附（scrollBy 偏差）
 * 兜底居中——不复制一份 Kotlin 数学与 C++ 双口径漂移。
 */
object NativeLyricCenter {

    // 探活到符号级：只 loadLibrary 成功不算可用——老 so 缺
    // lyric_center 符号时 isAvailable=true，首个 native 调用在
    // 组合期抛 UnsatisfiedLinkError 直接崩，兜底路径永远进不去
    val isAvailable: Boolean = runCatching {
        System.loadLibrary("yieyu_native")
        nativeSettled(0f, 0f)
        true
    }.getOrDefault(false)

    /** 当前行目标中心（列表坐标 px）；默认设置 = 屏幕正中心 */
    fun desiredCenterPx(
        basis: LyricCenterBasis,
        reference: LyricCenterReference,
        offsetPercent: Float,
        viewportPx: Float,
        rootHeightPx: Int,
        listTopInRootPx: Float,
    ): Float = nativeDesiredCenterPx(
        basis.ordinal,
        reference.ordinal,
        offsetPercent,
        viewportPx,
        rootHeightPx,
        listTopInRootPx,
    )

    /** 播放页歌词窗目标中心：窗口中心 + 偏移% */
    fun windowCenterPx(viewportPx: Float, offsetPercent: Float): Float =
        nativeWindowCenterPx(viewportPx, offsetPercent)

    /** 首/末行也能居中的上下内边距 */
    fun contentPaddingPx(viewportPx: Float, desiredCenterPx: Float): Float =
        nativeContentPaddingPx(viewportPx, desiredCenterPx)

    /** 目标行偏差：可见行实测（anchor=目标）或最近可见行外推，同一公式 */
    fun estimatedDeltaPx(
        targetIndex: Int,
        anchorIndex: Int,
        anchorOffsetPx: Int,
        anchorSizePx: Int,
        estimatedItemPx: Float,
        desiredCenterPx: Float,
    ): Float = nativeEstimatedDeltaPx(
        targetIndex,
        anchorIndex,
        anchorOffsetPx,
        anchorSizePx,
        estimatedItemPx,
        desiredCenterPx,
    )

    /** 粗落点行高估算：可见行高度中位数 */
    fun estimatedItemPx(visibleItemSizesPx: IntArray, fallbackPx: Float): Float =
        nativeEstimatedItemPx(visibleItemSizesPx, fallbackPx)

    /** 粗落点 scrollOffset */
    fun coarseScrollOffsetPx(
        desiredCenterPx: Float,
        estimatedItemPx: Float,
        contentPaddingPx: Float,
    ): Int = nativeCoarseScrollOffsetPx(
        desiredCenterPx,
        estimatedItemPx,
        contentPaddingPx,
    )

    /** 跟随时长 → 弹簧角频率 */
    fun springOmega(scrollDurationMs: Int): Float =
        nativeSpringOmega(scrollDurationMs)

    /**
     * 临界阻尼弹簧单步：返回 (本帧滚动量, 新速度)。
     * JNI 结果打包在 Long 里（高/低 32 位 float 位模式），逐帧零分配。
     */
    fun springStep(
        deltaPx: Float,
        velocityPxPerSec: Float,
        dtSec: Float,
        omega: Float,
    ): Pair<Float, Float> {
        val packed = nativeSpringStep(deltaPx, velocityPxPerSec, dtSec, omega)
        return Float.fromBits((packed ushr 32).toInt()) to
            Float.fromBits(packed.toInt())
    }

    /** 是否已落稳中心 */
    fun settled(deltaPx: Float, velocityPxPerSec: Float): Boolean =
        nativeSettled(deltaPx, velocityPxPerSec)

    /** 手动浏览是否仍暂停跟随（时间驱动，手指状态丢失自动过期） */
    fun manualActive(
        nowMs: Long,
        fingerDownAtMs: Long,
        manualPauseUntilMs: Long,
        scrollInProgress: Boolean,
        programmaticScroll: Boolean,
        programmaticGraceUntilMs: Long,
    ): Boolean = nativeManualActive(
        nowMs,
        fingerDownAtMs,
        manualPauseUntilMs,
        scrollInProgress,
        programmaticScroll,
        programmaticGraceUntilMs,
    )

    private external fun nativeDesiredCenterPx(
        basis: Int,
        reference: Int,
        offsetPercent: Float,
        viewportPx: Float,
        rootHeightPx: Int,
        listTopInRootPx: Float,
    ): Float

    private external fun nativeWindowCenterPx(
        viewportPx: Float,
        offsetPercent: Float,
    ): Float

    private external fun nativeContentPaddingPx(
        viewportPx: Float,
        desiredCenterPx: Float,
    ): Float

    private external fun nativeEstimatedDeltaPx(
        targetIndex: Int,
        anchorIndex: Int,
        anchorOffsetPx: Int,
        anchorSizePx: Int,
        estimatedItemPx: Float,
        desiredCenterPx: Float,
    ): Float

    private external fun nativeEstimatedItemPx(
        sizes: IntArray,
        fallbackPx: Float,
    ): Float

    private external fun nativeCoarseScrollOffsetPx(
        desiredCenterPx: Float,
        estimatedItemPx: Float,
        contentPaddingPx: Float,
    ): Int

    private external fun nativeSpringOmega(scrollDurationMs: Int): Float

    private external fun nativeSpringStep(
        deltaPx: Float,
        velocityPxPerSec: Float,
        dtSec: Float,
        omega: Float,
    ): Long

    private external fun nativeSettled(
        deltaPx: Float,
        velocityPxPerSec: Float,
    ): Boolean

    private external fun nativeManualActive(
        nowMs: Long,
        fingerDownAtMs: Long,
        manualPauseUntilMs: Long,
        scrollInProgress: Boolean,
        programmaticScroll: Boolean,
        programmaticGraceUntilMs: Long,
    ): Boolean
}

package com.yieyu.core.nativebridge

import com.yieyu.core.domain.model.LyricCenterBasis
import com.yieyu.core.domain.model.LyricCenterReference

/**
 * 歌词居中纯数学的 JNI 出口（C++ 本体：lyric_center.h）。
 *
 * 只剩两个活口：沉浸歌词锚点位置与歌词窗锚点位置。旧滚动居中
 * 时代的内边距/偏差估算/弹簧步进/落稳/手动暂停判定已随锚点法
 * 无调用方，2026-12-14 清理死 API（C++ 头文件数学与 host 测试
 * 保留，JNI 出口只暴露实际调用的两个）。
 * so 不可用时 [isAvailable]=false，调用方走同口径 Kotlin 兜底
 * 公式（LyricCenter.lyricDesiredCenterPx / lyricWindowCenterPx）。
 */
object NativeLyricCenter {

    // 探活到符号级：只 loadLibrary 成功不算可用——老 so 缺
    // lyric_center 符号时 isAvailable=true，首个 native 调用在
    // 组合期抛 UnsatisfiedLinkError 直接崩，兜底路径永远进不去
    val isAvailable: Boolean = runCatching {
        System.loadLibrary("yieyu_native")
        nativeWindowCenterPx(0f, 0f)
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
}

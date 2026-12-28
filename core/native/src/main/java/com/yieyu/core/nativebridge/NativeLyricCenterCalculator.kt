package com.yieyu.core.nativebridge

import com.yieyu.core.domain.lyric.FallbackLyricCenterCalculator
import com.yieyu.core.domain.lyric.LyricCenterCalculator
import com.yieyu.core.domain.model.LyricCenterBasis
import com.yieyu.core.domain.model.LyricCenterReference

/** 歌词居中算法的 native 实现：so 可用走 C++ 纯数学，不可用落兜底公式。 */
object NativeLyricCenterCalculator : LyricCenterCalculator {
    override fun desiredCenterPx(
        basis: LyricCenterBasis,
        reference: LyricCenterReference,
        offsetPercent: Float,
        viewportPx: Float,
        rootHeightPx: Int,
        listTopInRootPx: Float,
    ): Float = when {
        NativeLyricCenter.isAvailable -> NativeLyricCenter.desiredCenterPx(
            basis, reference, offsetPercent, viewportPx, rootHeightPx,
            listTopInRootPx,
        )
        else -> FallbackLyricCenterCalculator.desiredCenterPx(
            basis, reference, offsetPercent, viewportPx, rootHeightPx,
            listTopInRootPx,
        )
    }

    override fun windowCenterPx(viewportPx: Float, offsetPercent: Float): Float =
        when {
            NativeLyricCenter.isAvailable ->
                NativeLyricCenter.windowCenterPx(viewportPx, offsetPercent)
            else -> FallbackLyricCenterCalculator.windowCenterPx(
                viewportPx, offsetPercent,
            )
        }
}

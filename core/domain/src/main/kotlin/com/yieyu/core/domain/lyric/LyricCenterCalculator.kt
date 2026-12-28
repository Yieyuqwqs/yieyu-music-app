package com.yieyu.core.domain.lyric

import com.yieyu.core.domain.model.LyricCenterBasis
import com.yieyu.core.domain.model.LyricCenterReference

/** 歌词锚点居中算法接口：实现住 core:native（C++ 纯数学），
 * core:ui 只认本接口，app 组装注入。 */
interface LyricCenterCalculator {
    fun desiredCenterPx(
        basis: LyricCenterBasis,
        reference: LyricCenterReference,
        offsetPercent: Float,
        viewportPx: Float,
        rootHeightPx: Int,
        listTopInRootPx: Float,
    ): Float

    fun windowCenterPx(viewportPx: Float, offsetPercent: Float): Float
}

/** so 不可用时兜底公式，与 C++ 同口径：默认屏幕正中心换算、偏移钳制。
 * 公式改动须两边同步。 */
object FallbackLyricCenterCalculator : LyricCenterCalculator {
    override fun desiredCenterPx(
        basis: LyricCenterBasis,
        reference: LyricCenterReference,
        offsetPercent: Float,
        viewportPx: Float,
        rootHeightPx: Int,
        listTopInRootPx: Float,
    ): Float {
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
        return (referenceCenterPx +
            offsetPercent.coerceIn(-50f, 50f) / 100f * basisHeightPx)
            .coerceIn(0f, viewportPx)
    }

    override fun windowCenterPx(viewportPx: Float, offsetPercent: Float): Float =
        (viewportPx / 2f +
            offsetPercent.coerceIn(-50f, 50f) / 100f * viewportPx)
            .coerceIn(0f, viewportPx)
}

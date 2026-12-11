package com.yieyu.core.domain.util

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * WCAG 对比度计算（纯 ARGB 整数，不依赖 Android / Compose）。
 *
 * 用途：强调色是用户随便选的、背景图是用户随便换的，
 * 渲染前把强调色往「在当前文字模式下看得清」的方向推到对比度达标，
 * 而不是指望用户自己选对颜色。
 */
object Contrast {

    /** 正文文字的 WCAG AA 门槛 */
    const val AA_NORMAL_TEXT = 4.5

    /** 大字 / 图标 / 强调元素的门槛 */
    const val AA_LARGE_TEXT = 3.0

    /** sRGB 相对亮度 0..1（忽略 alpha） */
    fun relativeLuminance(argb: Int): Double {
        fun channel(shift: Int): Double {
            val srgb = ((argb shr shift) and 0xFF) / 255.0
            return if (srgb <= 0.04045) srgb / 12.92 else ((srgb + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    }

    /** 两色对比度 1..21，顺序无关 */
    fun ratio(foregroundArgb: Int, backgroundArgb: Int): Double {
        val l1 = relativeLuminance(foregroundArgb)
        val l2 = relativeLuminance(backgroundArgb)
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    /**
     * 把 [argb] 沿明暗方向推到达标：[darkText] 为 true 时底是浅的，
     * 颜色要压暗；为 false 时底是深的，颜色要提亮。
     * 已达标原样返回；推到黑/白仍不达标就返回黑/白（理论极限）。
     */
    fun ensureContrast(argb: Int, darkText: Boolean, minRatio: Double = AA_LARGE_TEXT): Int {
        val background = if (darkText) WHITE else BLACK
        var current = argb or ALPHA_OPAQUE
        if (ratio(current, background) >= minRatio) return current
        // 每步向黑/白混 6%，最多 40 步足够跨越整个明度区间
        repeat(40) {
            current = mix(current, backgroundTarget(darkText), 0.06f)
            if (ratio(current, background) >= minRatio) return current
        }
        return backgroundTarget(darkText)
    }

    /** 在 [argb] 上该用黑字还是白字（看哪个对比度高） */
    fun bestOnColor(argb: Int): Int =
        if (ratio(WHITE, argb) >= ratio(BLACK, argb)) WHITE else BLACK

    /** 两色线性混合，[fraction] 是 [to] 的权重 0..1 */
    fun mix(fromArgb: Int, toArgb: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        fun ch(shift: Int): Int {
            val from = (fromArgb shr shift) and 0xFF
            val to = (toArgb shr shift) and 0xFF
            return (from + (to - from) * f).toInt().coerceIn(0, 255)
        }
        return ALPHA_OPAQUE or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private fun backgroundTarget(darkText: Boolean): Int = if (darkText) BLACK else WHITE

    private const val WHITE: Int = 0xFFFFFFFF.toInt()
    private const val BLACK: Int = 0xFF000000.toInt()
    private const val ALPHA_OPAQUE: Int = 0xFF000000.toInt()
}

package com.yieyu.core.nativebridge

import kotlin.math.cos
import kotlin.math.sin

/** DJ 双碟混音数学（等功率推子律 + BPM 同步，内核 dsp/dj_mix.h） */
object NativeDjMix {

    data class Gains(val gainA: Float, val gainB: Float)

    data class Sync(
        val ratio: Float,
        /** true = ±8% 行程内真对齐；false = 超程贴边，如实标注 */
        val reachable: Boolean,
        val effectiveBpm: Float,
    )

    /** x=-1 全 A，+1 全 B，0 等功率中点（各约 0.707） */
    fun crossfadeGains(x: Float): Gains {
        val clamped = if (x.isFinite()) x.coerceIn(-1f, 1f) else 0f
        if (NativeAudioBridge.isUsable) {
            try {
                val out = FloatArray(2)
                nativeCrossfadeGains(clamped, out)
                return Gains(out[0], out[1])
            } catch (e: LinkageError) {
                // 落到同公式兜底：推子不能因为 so 缺失就不能混音
            }
        }
        val angle = (clamped + 1f) * Math.PI / 4.0
        return Gains(cos(angle).toFloat(), sin(angle).toFloat())
    }

    /** 把 B 对齐到 A；任一 BPM 未知返回 null（不编对齐） */
    fun syncRatio(bpmA: Float, bpmB: Float): Sync? {
        if (bpmA <= 0f || bpmB <= 0f || !bpmA.isFinite() || !bpmB.isFinite()) return null
        if (NativeAudioBridge.isUsable) {
            try {
                val out = FloatArray(3)
                nativeSyncRatio(bpmA, bpmB, out)
                return Sync(out[0], out[1] != 0f, out[2])
            } catch (e: LinkageError) {
                // 同公式兜底
            }
        }
        val wanted = bpmA / bpmB
        val ratio = wanted.coerceIn(0.92f, 1.08f)
        return Sync(ratio, wanted in 0.92f..1.08f, bpmB * ratio)
    }

    private external fun nativeCrossfadeGains(x: Float, out: FloatArray)
    private external fun nativeSyncRatio(bpmA: Float, bpmB: Float, out: FloatArray)
}

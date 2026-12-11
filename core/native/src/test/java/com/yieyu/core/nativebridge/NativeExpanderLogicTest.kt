package com.yieyu.core.nativebridge

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 动态范围扩展器参数纯逻辑测试（内核数值验证在
 * core/native/src/test/host/expander_host_test.cpp）。
 */
class NativeExpanderLogicTest {

    @Test
    fun params_normalizedClampsToKernelRanges() {
        val normalized = NativeExpander.Params(
            mode = 7,
            thresholdDb = -100f,
            ratio = 50f,
            attackMs = 0f,
            releaseMs = 5000f,
        ).normalized()
        // 非法模式回向下扩展，其余钳到内核区间
        assertEquals(NativeExpander.MODE_DOWNWARD, normalized.mode)
        assertEquals(-60f, normalized.thresholdDb, 0.001f)
        assertEquals(10f, normalized.ratio, 0.001f)
        assertEquals(0.1f, normalized.attackMs, 0.001f)
        assertEquals(1000f, normalized.releaseMs, 0.001f)
    }

    @Test
    fun params_normalizedNonFiniteFallsBackToDefaults() {
        val normalized = NativeExpander.Params(
            mode = NativeExpander.MODE_UPWARD,
            thresholdDb = Float.NaN,
            ratio = Float.POSITIVE_INFINITY,
            attackMs = Float.NaN,
            releaseMs = Float.NEGATIVE_INFINITY,
        ).normalized()
        assertEquals(NativeExpander.MODE_UPWARD, normalized.mode)
        assertEquals(
            NativeExpander.DEFAULT_THRESHOLD_DB, normalized.thresholdDb, 0.001f,
        )
        assertEquals(NativeExpander.DEFAULT_RATIO, normalized.ratio, 0.001f)
        assertEquals(
            NativeExpander.DEFAULT_ATTACK_MS, normalized.attackMs, 0.001f,
        )
        assertEquals(
            NativeExpander.DEFAULT_RELEASE_MS, normalized.releaseMs, 0.001f,
        )
    }

    @Test
    fun params_defaultsAreDownwardGentle() {
        val params = NativeExpander.Params()
        assertEquals(NativeExpander.MODE_DOWNWARD, params.mode)
        assertEquals(-24f, params.thresholdDb, 0.001f)
        assertEquals(2f, params.ratio, 0.001f)
    }
}

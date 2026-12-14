package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Test

class FiniteMathTest {

    @Test
    fun finiteOr_keepsFinite_replacesNonFinite() {
        assertEquals(1.5f, 1.5f.finiteOr(0f), 0f)
        assertEquals(0f, Float.NaN.finiteOr(0f), 0f)
        assertEquals(0.5f, Float.POSITIVE_INFINITY.finiteOr(0.5f), 0f)
        assertEquals(0.5f, Float.NEGATIVE_INFINITY.finiteOr(0.5f), 0f)
        assertEquals(2.5, 2.5.finiteOr(0.0), 0.0)
        assertEquals(0.0, Double.NaN.finiteOr(0.0), 0.0)
    }

    @Test
    fun finiteCoerceIn_clampsFinite_fallbackUnclamped() {
        assertEquals(1f, 3f.finiteCoerceIn(-1f, 1f, 0f), 0f)
        assertEquals(-1f, (-3f).finiteCoerceIn(-1f, 1f, 0f), 0f)
        assertEquals(0.25f, 0.25f.finiteCoerceIn(-1f, 1f, 0f), 0f)
        assertEquals(0f, Float.NaN.finiteCoerceIn(-1f, 1f, 0f), 0f)
        // fallback 不再钳制：与原三元 else 分支逐字一致
        assertEquals(9f, Float.POSITIVE_INFINITY.finiteCoerceIn(-1f, 1f, 9f), 0f)
    }

    @Test
    fun asBit_trueIsOne_falseIsZero() {
        assertEquals(1, true.asBit())
        assertEquals(0, false.asBit())
        assertEquals(2, listOf(true, false, true).sumOf { it.asBit() })
    }
}

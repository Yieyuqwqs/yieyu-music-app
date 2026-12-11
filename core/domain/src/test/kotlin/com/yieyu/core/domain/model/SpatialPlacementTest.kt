package com.yieyu.core.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpatialPlacementTest {

    @Test
    fun origin_isTransparent() {
        val params = SpatialPlacementLogic.params(0f, 0f)
        assertTrue(params.isTransparent)
        assertEquals("居中原样", SpatialPlacementLogic.describe(0f, 0f))
    }

    @Test
    fun hardLeft_pansDelaysAndShadowsRightEar() {
        val params = SpatialPlacementLogic.params(-1f, 0f)
        assertEquals(1f, params.leftGain, 0.001f)
        assertEquals(0f, params.rightGain, 0.001f)
        assertEquals(0f, params.leftDelayMs, 0.001f)
        assertEquals(SpatialPlacementLogic.MAX_ITD_MS, params.rightDelayMs, 0.001f)
        assertEquals(1f, params.leftLowpass, 0.001f)
        assertEquals(SpatialPlacementLogic.HEAD_SHADOW_MIN, params.rightLowpass, 0.001f)
        assertEquals("正左侧", SpatialPlacementLogic.describe(-1f, 0f))
    }

    @Test
    fun hardRight_mirrorsLeft() {
        val left = SpatialPlacementLogic.params(-0.8f, 0.3f)
        val right = SpatialPlacementLogic.params(0.8f, 0.3f)
        assertEquals(left.leftGain, right.rightGain, 0.001f)
        assertEquals(left.rightGain, right.leftGain, 0.001f)
        assertEquals(left.rightDelayMs, right.leftDelayMs, 0.001f)
        assertEquals(left.rightLowpass, right.leftLowpass, 0.001f)
    }

    @Test
    fun behindFar_darkensReflectsAndConverges() {
        val behind = SpatialPlacementLogic.params(0f, -1f)
        assertTrue(behind.leftGain < 1f)
        assertEquals(behind.leftGain, behind.rightGain, 0.001f)
        assertEquals(
            SpatialPlacementLogic.BEHIND_LOWPASS_MIN, behind.leftLowpass, 0.001f,
        )
        assertEquals(
            SpatialPlacementLogic.MAX_REFLECTION, behind.reflectionGain, 0.001f,
        )
        assertEquals(
            SpatialPlacementLogic.MAX_MONO_BLEND, behind.monoBlend, 0.001f,
        )
        assertEquals("脑后远处", SpatialPlacementLogic.describe(0f, -1f))
    }

    @Test
    fun frontNear_isLouderAndClear() {
        val front = SpatialPlacementLogic.params(0f, 1f)
        assertTrue(front.leftGain > 1f)
        assertEquals(1f, front.leftLowpass, 0.001f)
        assertEquals(0f, front.reflectionGain, 0.001f)
        assertEquals("正前近处", SpatialPlacementLogic.describe(0f, 1f))
    }

    @Test
    fun outOfRangeAndNaN_clampSafely() {
        val clamped = SpatialPlacementLogic.params(5f, -5f)
        val edge = SpatialPlacementLogic.params(1f, -1f)
        assertEquals(edge.leftGain, clamped.leftGain, 0.001f)
        assertTrue(SpatialPlacementLogic.params(Float.NaN, Float.NaN).isTransparent)
    }

    @Test
    fun describe_quadrants() {
        assertEquals("左前方", SpatialPlacementLogic.describe(-0.5f, 0.5f))
        assertEquals("右后方", SpatialPlacementLogic.describe(0.5f, -0.5f))
    }
}

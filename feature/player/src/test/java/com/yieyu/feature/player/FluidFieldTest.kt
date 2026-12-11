package com.yieyu.feature.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FluidFieldTest {

    @Test
    fun particles_stayInBoundsAndMoveWithSpectrum() {
        val field = FluidField(FluidQuality.FULL.particleCount)
        val startX = field.x.copyOf()
        val loud = FloatArray(32) { 0.9f }
        repeat(120) { field.step(1f / 60f, loud, pulse = 0.8f) }
        for (i in 0 until field.particleCount) {
            assertTrue(field.x[i] in 0f..1f)
            assertTrue(field.y[i] in 0f..1f)
            assertTrue(field.prevX[i] in 0f..1f)
            assertTrue(field.prevY[i] in 0f..1f)
        }
        // 响亮频谱下粒子确实动了（不是静止假画面）
        val moved = (0 until field.particleCount).count {
            kotlin.math.abs(field.x[it] - startX[it]) > 0.001f
        }
        assertTrue(moved > field.particleCount / 2)
        assertTrue(field.energy > 0.5f)
        assertTrue(field.bass > 0.5f)
    }

    @Test
    fun silence_energyDecaysToZero() {
        val field = FluidField(64)
        val loud = FloatArray(32) { 1f }
        repeat(60) { field.step(1f / 60f, loud, pulse = 0f) }
        assertTrue(field.energy > 0.5f)
        val silent = FloatArray(32)
        repeat(600) { field.step(1f / 60f, silent, pulse = 0f) }
        assertTrue(field.energy < 0.01f)
        assertTrue(field.smoothedBins.all { it < 0.01f })
    }

    @Test
    fun step_clampsHugeDtAndHandlesEmptyBins() {
        val field = FluidField(16)
        // 切后台回来 dt 很大：封顶后粒子不瞬移出界
        field.step(10f, FloatArray(0), pulse = 1f)
        assertTrue(field.x.all { it in 0f..1f })
        assertTrue(field.y.all { it in 0f..1f })
        // dt=0 不推进
        val before = field.x.copyOf()
        field.step(0f, FloatArray(32) { 1f }, pulse = 1f)
        assertTrue(before.contentEquals(field.x))
    }

    @Test
    fun deterministic_sameSeedSameLayout() {
        val a = FluidField(50)
        val b = FluidField(50)
        assertTrue(a.x.contentEquals(b.x))
        assertTrue(a.y.contentEquals(b.y))
        val bins = FloatArray(32) { it / 32f }
        repeat(30) {
            a.step(1f / 60f, bins, pulse = 0.5f)
            b.step(1f / 60f, bins, pulse = 0.5f)
        }
        assertTrue(a.x.contentEquals(b.x))
    }

    @Test
    fun quality_powerSaverAndLowBatteryDegrade() {
        assertEquals(
            FluidQuality.FULL,
            FluidQuality.choose(powerSaveMode = false, batteryPercent = 80, charging = false),
        )
        assertEquals(
            FluidQuality.POWER_SAVER,
            FluidQuality.choose(powerSaveMode = true, batteryPercent = 80, charging = false),
        )
        assertEquals(
            FluidQuality.POWER_SAVER,
            FluidQuality.choose(
                powerSaveMode = false,
                batteryPercent = FluidQuality.LOW_BATTERY_PERCENT - 1,
                charging = false,
            ),
        )
        // 低电量但充电中不降档；电量未知（-1）不降档
        assertEquals(
            FluidQuality.FULL,
            FluidQuality.choose(powerSaveMode = false, batteryPercent = 5, charging = true),
        )
        assertEquals(
            FluidQuality.FULL,
            FluidQuality.choose(powerSaveMode = false, batteryPercent = -1, charging = false),
        )
        // 省电档粒子更少、帧间隔更长
        assertTrue(
            FluidQuality.POWER_SAVER.particleCount < FluidQuality.FULL.particleCount,
        )
        assertTrue(
            FluidQuality.POWER_SAVER.minFrameIntervalMs >
                FluidQuality.FULL.minFrameIntervalMs,
        )
    }

    @Test
    fun frameThrottle_respectsMinInterval() {
        assertTrue(FluidQuality.shouldDrawFrame(FluidQuality.FULL, 0L, 100L))
        assertFalse(
            FluidQuality.shouldDrawFrame(
                FluidQuality.FULL,
                lastFrameMs = 100L,
                nowMs = 100L + FluidQuality.FULL.minFrameIntervalMs - 1,
            ),
        )
        assertTrue(
            FluidQuality.shouldDrawFrame(
                FluidQuality.FULL,
                lastFrameMs = 100L,
                nowMs = 100L + FluidQuality.FULL.minFrameIntervalMs,
            ),
        )
        // 120Hz 屏（8ms 一帧）在省电档被节流到 30fps
        assertFalse(
            FluidQuality.shouldDrawFrame(FluidQuality.POWER_SAVER, 100L, 108L),
        )
    }
}

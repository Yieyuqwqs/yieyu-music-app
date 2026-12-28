package com.yieyu.core.player

import org.junit.Assert.assertEquals
import org.junit.Test

class WallpaperDegradeTest {

    private fun feed(
        state: WallpaperDegradeState,
        frameMs: Long,
        frames: Int,
    ): WallpaperDegradeState =
        (1..frames).fold(state) { acc, _ -> acc.onFrame(frameMs) }

    @Test
    fun sustainedJank_stepsDownToStatic() {
        var state = WallpaperDegradeState()
        state = feed(state, 50L, 89)
        assertEquals(WallpaperTier.FULL, state.tier)
        state = feed(state, 50L, 1)
        assertEquals(WallpaperTier.REDUCED, state.tier)
        state = feed(state, 50L, 90)
        assertEquals(WallpaperTier.STATIC, state.tier)
        state = feed(state, 50L, 90)
        assertEquals(WallpaperTier.STATIC, state.tier)
    }

    @Test
    fun singleSpike_doesNotDegrade() {
        var state = WallpaperDegradeState()
        state = feed(state, 16L, 100)
        state = state.onFrame(200L)
        state = feed(state, 16L, 100)
        assertEquals(WallpaperTier.FULL, state.tier)
    }

    @Test
    fun holder_tierChangesOnlyAtThresholds() {
        val holder = WallpaperDegradeHolder()
        val changes = mutableListOf<WallpaperTier>()
        var last = WallpaperTier.FULL
        fun feed(frameMs: Long, frames: Int) {
            repeat(frames) {
                val tier = holder.onFrame(frameMs)
                changes += listOf(tier).filter { it != last }
                last = tier
            }
        }
        feed(16L, 3600)
        assertEquals(emptyList<WallpaperTier>(), changes)
        feed(50L, 90)
        assertEquals(listOf(WallpaperTier.REDUCED), changes)
        feed(16L, 600)
        assertEquals(
            listOf(WallpaperTier.REDUCED, WallpaperTier.FULL), changes,
        )
    }

    @Test
    fun recovery_needsLongStableStreak() {
        var state = WallpaperDegradeState(tier = WallpaperTier.STATIC)
        state = feed(state, 16L, 599)
        assertEquals(WallpaperTier.STATIC, state.tier)
        state = feed(state, 16L, 1)
        assertEquals(WallpaperTier.REDUCED, state.tier)
        state = feed(state, 16L, 600)
        assertEquals(WallpaperTier.FULL, state.tier)
    }
}

package com.yieyu.core.ui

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

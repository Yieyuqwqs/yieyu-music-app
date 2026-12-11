package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContrastTest {

    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()

    @Test
    fun ratio_blackWhite_is21() {
        assertEquals(21.0, Contrast.ratio(black, white), 0.01)
        assertEquals(21.0, Contrast.ratio(white, black), 0.01)
        assertEquals(1.0, Contrast.ratio(white, white), 0.001)
    }

    @Test
    fun ensureContrast_darkTextMode_darkensPaleAccent() {
        // 浅黄强调色压在浅色底上几乎看不见，必须被压暗到达标
        val pale = 0xFFFFE082.toInt()
        val fixed = Contrast.ensureContrast(pale, darkText = true)
        assertTrue(Contrast.ratio(fixed, white) >= Contrast.AA_LARGE_TEXT)
        assertTrue(Contrast.relativeLuminance(fixed) < Contrast.relativeLuminance(pale))
    }

    @Test
    fun ensureContrast_lightTextMode_lightensDarkAccent() {
        val dark = 0xFF1A237E.toInt()
        val fixed = Contrast.ensureContrast(dark, darkText = false)
        assertTrue(Contrast.ratio(fixed, black) >= Contrast.AA_LARGE_TEXT)
        assertTrue(Contrast.relativeLuminance(fixed) > Contrast.relativeLuminance(dark))
    }

    @Test
    fun ensureContrast_alreadyPassing_isUnchanged() {
        val ink = 0xFF3D5A80.toInt()
        assertEquals(ink, Contrast.ensureContrast(ink, darkText = true))
    }

    @Test
    fun bestOnColor_picksReadableSide() {
        assertEquals(black, Contrast.bestOnColor(white))
        assertEquals(white, Contrast.bestOnColor(black))
    }

    @Test
    fun mix_endpointsAndMidpoint() {
        assertEquals(black, Contrast.mix(black, white, 0f))
        assertEquals(white, Contrast.mix(black, white, 1f))
        val mid = Contrast.mix(black, white, 0.5f)
        assertEquals(0xFF7F7F7F.toInt(), mid)
    }
}

package com.yieyu.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 全 App 0.618 软锚点令牌：比例管构图，触控下限不被压缩 */
class YieYuLayoutTest {

    @Test
    fun fractions_sumToOne() {
        assertEquals(
            1f,
            YieYuLayout.VISUAL_FRACTION + YieYuLayout.CONTROL_FRACTION,
            0.001f,
        )
        assertEquals(0.618f, YieYuLayout.SHEET_FRACTION, 0.001f)
    }

    @Test
    fun sheetHeight_isGoldenFractionWithFloor() {
        assertEquals(850f * 0.618f, YieYuLayout.sheetMaxHeightDp(850f), 0.5f)
        // 矮屏面板不低于 320，内容在面板内滚动
        assertEquals(320f, YieYuLayout.sheetMaxHeightDp(400f), 0.5f)
    }

    @Test
    fun heroHeader_scalesAndClamps() {
        assertEquals(172f, YieYuLayout.heroHeaderHeightDp(850f), 1f)
        assertEquals(148f, YieYuLayout.heroHeaderHeightDp(640f), 0.5f)
        assertEquals(192f, YieYuLayout.heroHeaderHeightDp(1200f), 0.5f)
    }

    @Test
    fun touchTargets_neverBelow48() {
        assertTrue(YieYuLayout.minTouchTarget.value >= 48f)
        assertTrue(YieYuLayout.rowMinHeight.value >= 48f)
    }

    @Test
    fun spacing_followsGoldenRhythm() {
        val steps = listOf(
            YieYuLayout.spaceXs.value,
            YieYuLayout.spaceSm.value,
            YieYuLayout.spaceMd.value,
            YieYuLayout.spaceLg.value,
        )
        steps.zipWithNext { a, b ->
            assertEquals(1.618f, b / a, 0.05f)
        }
    }
}

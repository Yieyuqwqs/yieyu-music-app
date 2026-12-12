package com.yieyu.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 歌词跟随/居中纯数学：钉住旧实现的三个偏差——
 * 歌词窗按上一行顶对齐、沉浸歌词按视口中心而非屏幕中心、
 * 内边距不足让首/末行到不了中心。
 */
class LyricFollowTest {

    @Test
    fun centerDelta_zeroWhenItemCenterOnTarget() {
        // 行顶 300、高 64，中心 332；目标中心 332 时偏差为 0
        assertEquals(0f, lyricCenterDeltaPx(300, 64, 332f), 0.001f)
        // 当前行偏下 40px 需要向上滚 40px
        assertEquals(40f, lyricCenterDeltaPx(340, 64, 332f), 0.001f)
        assertEquals(-40f, lyricCenterDeltaPx(260, 64, 332f), 0.001f)
    }

    @Test
    fun screenCenterInList_subtractsTopBarOffset() {
        // 屏幕（根布局）800dp，顶栏把列表推到 110dp 处、视口 690dp：
        // 屏幕中心 400 在列表坐标里是 290，不是视口中心 345——
        // 旧实现按 345 居中，当前行恒在屏幕中心下方 55dp
        assertEquals(
            290f,
            lyricScreenCenterInListPx(rootHeightPx = 800, listTopInRootPx = 110f, viewportPx = 690f),
            0.001f,
        )
        // 量不到根高时退回视口中心；目标钳在视口内
        assertEquals(345f, lyricScreenCenterInListPx(0, 110f, 690f), 0.001f)
        assertEquals(0f, lyricScreenCenterInListPx(800, 500f, 690f), 0.001f)
        assertEquals(690f, lyricScreenCenterInListPx(800, -400f, 690f), 0.001f)
    }

    @Test
    fun contentPadding_coversBothEnds() {
        // 视口 690、目标中心 290：内边距须盖住 max(290, 400)=400，
        // 否则末行被滚动范围钳住到不了中心（旧 180dp 两端都不够）
        assertEquals(400f, lyricContentPaddingPx(690f, 290f), 0.001f)
        // 歌词窗 78dp、中心 39：内边距 39，首行中心能落到 39
        // （旧 52dp 时首行中心最低 52+行高/2，永远在中心下方）
        assertEquals(39f, lyricContentPaddingPx(78f, 39f), 0.001f)
    }

    @Test
    fun lazyIndex_preludeItemShiftsLines() {
        assertEquals(0, lyricLazyIndex(activeIndex = -1, hasPreludeItem = true))
        assertEquals(0, lyricLazyIndex(activeIndex = 0, hasPreludeItem = false))
        assertEquals(6, lyricLazyIndex(activeIndex = 5, hasPreludeItem = true))
        assertEquals(5, lyricLazyIndex(activeIndex = 5, hasPreludeItem = false))
    }

    @Test
    fun offCenter_notVisibleOrBeyondThreshold() {
        assertTrue(lyricOffCenter(deltaPx = null, thresholdPx = 20f))
        assertTrue(lyricOffCenter(deltaPx = 21f, thresholdPx = 20f))
        assertTrue(lyricOffCenter(deltaPx = -21f, thresholdPx = 20f))
        assertFalse(lyricOffCenter(deltaPx = 20f, thresholdPx = 20f))
        assertFalse(lyricOffCenter(deltaPx = 0f, thresholdPx = 20f))
    }
}

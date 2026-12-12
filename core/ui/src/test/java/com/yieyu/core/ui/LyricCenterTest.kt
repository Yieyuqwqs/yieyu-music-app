package com.yieyu.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 歌词居中 Kotlin 侧只剩下标映射与交错位移；
 * 居中/弹簧纯数学在 C++（lyric_center.h），
 * 由 core/native/src/test/host/lyric_center_host_test.cpp 钉住。
 */
class LyricCenterTest {

    @Test
    fun lazyIndex_preludeItemShiftsLines() {
        assertEquals(0, lyricLazyIndex(activeIndex = -1, hasPreludeItem = true))
        assertEquals(6, lyricLazyIndex(activeIndex = 5, hasPreludeItem = true))
        assertEquals(5, lyricLazyIndex(activeIndex = 5, hasPreludeItem = false))
    }

    @Test
    fun landingRecheck_measuredDeltaMustBeWithinTolerance() {
        // 落点复查只认实测：目标行中心对齐目标中心才算完成；
        // 不可见（null）或偏出容差都必须再居中，不能完成即沉底。
        assertEquals(0f, lyricLandingDeltaPx(900, 96, 948f), 0.001f)
        assertFalse(lyricLandingNeedsRecheck(0f))
        assertFalse(lyricLandingNeedsRecheck(2f))
        assertFalse(lyricLandingNeedsRecheck(-2f))
        assertTrue(lyricLandingNeedsRecheck(2.1f))
        assertTrue(lyricLandingNeedsRecheck(-120f))
        assertTrue(lyricLandingNeedsRecheck(null))
    }

    @Test
    fun staggerStartOffset_neverSnapsBackToFullAmplitude() {
        assertEquals(28f, lyricStaggerStartOffset(4f, 28f, 1), 0.001f)
        assertEquals(40f, lyricStaggerStartOffset(40f, 28f, 1), 0.001f)
        assertEquals(-28f, lyricStaggerStartOffset(-4f, 28f, -1), 0.001f)
        assertEquals(0f, lyricStaggerStartOffset(10f, 28f, 0), 0.001f)
    }
}

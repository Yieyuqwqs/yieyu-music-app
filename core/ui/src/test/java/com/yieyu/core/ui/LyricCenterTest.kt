package com.yieyu.core.ui

import org.junit.Assert.assertEquals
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
    fun staggerStartOffset_neverSnapsBackToFullAmplitude() {
        assertEquals(28f, lyricStaggerStartOffset(4f, 28f, 1), 0.001f)
        assertEquals(40f, lyricStaggerStartOffset(40f, 28f, 1), 0.001f)
        assertEquals(-28f, lyricStaggerStartOffset(-4f, 28f, -1), 0.001f)
        assertEquals(0f, lyricStaggerStartOffset(10f, 28f, 0), 0.001f)
    }
}

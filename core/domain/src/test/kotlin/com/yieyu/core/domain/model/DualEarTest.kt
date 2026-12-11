package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DualEarTest {

    @Test
    fun mixFrame_leftEarOnly() {
        val frame = DualEarLogic.mixFrameToEar(1000, 3000, EarSide.LEFT)
        assertArrayEquals(intArrayOf(2000, 0), frame)
    }

    @Test
    fun mixFrame_rightEarOnly() {
        val frame = DualEarLogic.mixFrameToEar(1000, 3000, EarSide.RIGHT)
        assertArrayEquals(intArrayOf(0, 2000), frame)
    }

    @Test
    fun mixFrame_noOverflowAtExtremes() {
        val frame = DualEarLogic.mixFrameToEar(
            Short.MAX_VALUE, Short.MAX_VALUE, EarSide.LEFT,
        )
        assertEquals(Short.MAX_VALUE.toInt(), frame[0])
        val negative = DualEarLogic.mixFrameToEar(
            Short.MIN_VALUE, Short.MIN_VALUE, EarSide.RIGHT,
        )
        assertEquals(Short.MIN_VALUE.toInt(), negative[1])
    }

    @Test
    fun mixMono_toTargetEar() {
        assertArrayEquals(
            intArrayOf(500, 0),
            DualEarLogic.mixMonoFrameToEar(500, EarSide.LEFT),
        )
        assertArrayEquals(
            intArrayOf(0, 500),
            DualEarLogic.mixMonoFrameToEar(500, EarSide.RIGHT),
        )
    }

    @Test
    fun clampVolume_boundsAndNaN() {
        assertEquals(0f, DualEarLogic.clampVolume(-1f), 0.001f)
        assertEquals(1f, DualEarLogic.clampVolume(2f), 0.001f)
        assertEquals(
            DualEarLogic.DEFAULT_VOLUME,
            DualEarLogic.clampVolume(Float.NaN),
            0.001f,
        )
    }

    @Test
    fun isSameSong_identityByPlatformAndId() {
        val a = Song(id = "1", title = "歌", artist = "手", source = MusicPlatform.NETEASE)
        val b = a.copy(title = "歌（另一版）")
        val c = a.copy(source = MusicPlatform.QQ)
        assertTrue(DualEarLogic.isSameSong(a, b))
        assertFalse(DualEarLogic.isSameSong(a, c))
        assertFalse(DualEarLogic.isSameSong(a, null))
    }
}

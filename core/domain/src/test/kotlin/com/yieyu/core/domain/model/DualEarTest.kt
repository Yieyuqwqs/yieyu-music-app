package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    private fun song(id: String) =
        Song(id = id, title = "歌$id", artist = "歌手", source = MusicPlatform.NETEASE)

    @Test
    fun earQueue_poolDedupAndPickedIndex() {
        val pool = listOf(song("a"), song("b"), song("a"), song("c"))
        val queue = DualEarQueueLogic.buildQueue(pool, song("b"))
        assertEquals(listOf("a", "b", "c"), queue.songs.map { it.id })
        assertEquals(1, queue.index)
        // 选的歌不在池里：单曲成队，不编造续播
        val solo = DualEarQueueLogic.buildQueue(pool, song("z"))
        assertEquals(listOf("z"), solo.songs.map { it.id })
        assertEquals(0, solo.index)
    }

    @Test
    fun earAutoNext_modes() {
        assertEquals(
            2,
            DualEarQueueLogic.autoNextIndex(1, 3, DualEarPlayMode.SEQUENCE),
        )
        assertNull(
            DualEarQueueLogic.autoNextIndex(2, 3, DualEarPlayMode.SEQUENCE),
        )
        assertEquals(
            0,
            DualEarQueueLogic.autoNextIndex(2, 3, DualEarPlayMode.LIST_LOOP),
        )
        assertEquals(
            2,
            DualEarQueueLogic.autoNextIndex(2, 3, DualEarPlayMode.SINGLE_LOOP),
        )
        // 随机候选撞当前曲顺延，不连播同一首
        assertEquals(
            2,
            DualEarQueueLogic.autoNextIndex(1, 3, DualEarPlayMode.SHUFFLE, 1),
        )
        assertNull(DualEarQueueLogic.autoNextIndex(0, 0, DualEarPlayMode.LIST_LOOP))
    }

    @Test
    fun earManualNext_singleLoopStillChangesSong() {
        assertEquals(
            0,
            DualEarQueueLogic.manualNextIndex(2, 3, DualEarPlayMode.SINGLE_LOOP),
        )
        assertEquals(
            0,
            DualEarQueueLogic.manualNextIndex(2, 3, DualEarPlayMode.SEQUENCE),
        )
    }

    @Test
    fun dualEarAction_parseAndNotificationContent() {
        assertEquals(
            DualEarAction.LEFT_NEXT,
            DualEarAction.fromAction("com.yieyu.action.dual_ear.LEFT_NEXT"),
        )
        assertNull(DualEarAction.fromAction("com.example.NOPE"))
        assertNull(DualEarAction.fromAction(null))

        val content = DualEarNotificationLogic.content(
            left = DualEarNotificationLogic.EarLine(
                song = song("a"), isPlaying = true,
                queueIndex = 0, queueSize = 3,
            ),
            right = DualEarNotificationLogic.EarLine(song = null, isPlaying = false),
        )
        assertTrue(content.bigText.contains("左耳：歌a"))
        assertTrue(content.bigText.contains("播放中"))
        assertTrue(content.bigText.contains("队列 1/3"))
        assertTrue(content.bigText.contains("右耳：未选歌"))
    }
}

package com.yieyu.core.player

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackStateTest {

    private fun song(id: String) = Song(id = id, title = id, artist = "a")
    private val queue = listOf(song("1"), song("2"), song("3"))

    @Test
    fun listLoop_wrapsAtBothEnds() {
        val last = PlaybackState(queue = queue, index = 2, playMode = PlayMode.LIST_LOOP)
        assertTrue("列表循环末尾下一首绕回第一首", last.hasNext)
        val first = PlaybackState(queue = queue, index = 0, playMode = PlayMode.LIST_LOOP)
        assertTrue("列表循环首曲上一首绕到最后一首", first.hasPrevious)
    }

    @Test
    fun gapless_defaultOff_noNextTrackPreResolve() {
        // 旧版口径：无缝（预解析下一首）默认关，用户开了才预解析
        assertFalse(PlaybackState().gaplessEnabled)
    }

    @Test
    fun singleLoop_doesNotWrap() {
        val last = PlaybackState(queue = queue, index = 2, playMode = PlayMode.SINGLE_LOOP)
        assertFalse(last.hasNext)
        val first = PlaybackState(queue = queue, index = 0, playMode = PlayMode.SINGLE_LOOP)
        assertFalse(first.hasPrevious)
        val middle = PlaybackState(queue = queue, index = 1, playMode = PlayMode.SINGLE_LOOP)
        assertTrue(middle.hasNext)
        assertTrue(middle.hasPrevious)
    }

    @Test
    fun singleSongQueue_hasNoNextOrPrevious() {
        val state = PlaybackState(queue = listOf(song("1")), index = 0)
        assertFalse(state.hasNext)
        assertFalse(state.hasPrevious)
    }

    @Test
    fun shuffle_wrapsLikeListLoop() {
        val last = PlaybackState(queue = queue, index = 2, playMode = PlayMode.SHUFFLE)
        assertTrue(last.hasNext)
        val first = PlaybackState(queue = queue, index = 0, playMode = PlayMode.SHUFFLE)
        assertTrue(first.hasPrevious)
    }

    @Test
    fun emptyOrInvalidIndex_hasNoNextOrPrevious() {
        assertFalse(PlaybackState().hasNext)
        assertFalse(PlaybackState().hasPrevious)
        // index 还没落位（-1）或越界（队列刚被清空的中间态）按钮必须禁用
        assertFalse(PlaybackState(queue = queue, index = -1).hasNext)
        assertFalse(PlaybackState(queue = queue, index = 3).hasNext)
        assertFalse(PlaybackState(queue = queue, index = 3).hasPrevious)
    }

    @Test
    fun playMode_nextCyclesThroughAllModes() {
        assertEquals(PlayMode.SINGLE_LOOP, PlayMode.LIST_LOOP.next())
        assertEquals(PlayMode.SHUFFLE, PlayMode.SINGLE_LOOP.next())
        assertEquals(PlayMode.LIST_LOOP, PlayMode.SHUFFLE.next())
    }

    @Test
    fun dataSaver_capsEffectiveQualityOnlyWhenMeteredAndLower() {
        val capped = PlaybackState(
            quality = AudioQuality.FLAC,
            dataSaverEnabled = true,
            dataSaverQuality = AudioQuality.STANDARD,
            meteredNetwork = true,
        )
        assertTrue(capped.dataSaverActive)
        assertEquals(AudioQuality.STANDARD, capped.effectiveQuality)
        // 回到 WiFi 立刻恢复用户档位；用户档位本身不被改写
        val wifi = capped.copy(meteredNetwork = false)
        assertFalse(wifi.dataSaverActive)
        assertEquals(AudioQuality.FLAC, wifi.effectiveQuality)
        // 上限高于用户档位时不抬升、不算封顶中
        val lowUser = capped.copy(quality = AudioQuality.STANDARD)
        assertFalse(lowUser.dataSaverActive)
        assertEquals(AudioQuality.STANDARD, lowUser.effectiveQuality)
        // 省流量关着时计费网络也不封顶
        assertFalse(capped.copy(dataSaverEnabled = false).dataSaverActive)
    }
}

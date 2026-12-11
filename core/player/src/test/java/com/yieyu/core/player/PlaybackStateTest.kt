package com.yieyu.core.player

import com.yieyu.core.domain.model.Song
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
}

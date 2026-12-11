package com.yieyu.feature.player

import com.yieyu.core.domain.model.Song
import com.yieyu.core.player.PlayMode
import com.yieyu.core.player.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueReducerTest {

    private fun song(id: String) = Song(id = id, title = "title-$id", artist = "artist")

    private val state = QueueUiState(
        queue = listOf(song("1"), song("2"), song("3")),
        currentIndex = 1,
    )

    @Test
    fun remove_beforeCurrent_shiftsIndex() {
        val next = QueueReducer.reduce(state, QueueIntent.Remove(0))
        assertEquals(listOf("2", "3"), next.queue.map { it.id })
        assertEquals(0, next.currentIndex)
    }

    @Test
    fun remove_current_keepsIndexOnNextSong() {
        val next = QueueReducer.reduce(state, QueueIntent.Remove(1))
        assertEquals(listOf("1", "3"), next.queue.map { it.id })
        assertEquals(1, next.currentIndex)
    }

    @Test
    fun move_current_followsSong() {
        val next = QueueReducer.reduce(state, QueueIntent.Move(1, 2))
        assertEquals(listOf("1", "3", "2"), next.queue.map { it.id })
        assertEquals(2, next.currentIndex)
    }

    @Test
    fun move_acrossCurrent_shiftsIndex() {
        val next = QueueReducer.reduce(state, QueueIntent.Move(0, 2))
        assertEquals(listOf("2", "3", "1"), next.queue.map { it.id })
        assertEquals(0, next.currentIndex)
    }

    @Test
    fun clearQueue_keepsCurrentOnly() {
        val next = QueueReducer.reduce(state, QueueIntent.ClearQueue)
        assertEquals(listOf("2"), next.queue.map { it.id })
        assertEquals(0, next.currentIndex)
    }

    @Test
    fun remove_afterCurrent_keepsIndex() {
        val next = QueueReducer.reduce(state, QueueIntent.Remove(2))
        assertEquals(listOf("1", "2"), next.queue.map { it.id })
        assertEquals(1, next.currentIndex)
    }

    @Test
    fun remove_currentAtEnd_fallsBackToNewLast() {
        val atEnd = state.copy(currentIndex = 2)
        val next = QueueReducer.reduce(atEnd, QueueIntent.Remove(2))
        assertEquals(listOf("1", "2"), next.queue.map { it.id })
        assertEquals(1, next.currentIndex)
    }

    @Test
    fun remove_onlySong_emptiesQueueAndIndex() {
        val single = QueueUiState(queue = listOf(song("1")), currentIndex = 0)
        val next = QueueReducer.reduce(single, QueueIntent.Remove(0))
        assertTrue(next.queue.isEmpty())
        assertEquals(-1, next.currentIndex)
        assertFalse(next.hasQueue)
    }

    @Test
    fun remove_outOfRange_isNoOp() {
        assertSame(state, QueueReducer.reduce(state, QueueIntent.Remove(3)))
        assertSame(state, QueueReducer.reduce(state, QueueIntent.Remove(-1)))
    }

    @Test
    fun move_reverseAcrossCurrent_shiftsIndex() {
        val next = QueueReducer.reduce(state, QueueIntent.Move(2, 0))
        assertEquals(listOf("3", "1", "2"), next.queue.map { it.id })
        assertEquals(2, next.currentIndex)
    }

    @Test
    fun move_notCrossingCurrent_keepsIndex() {
        val four = QueueUiState(
            queue = listOf(song("1"), song("2"), song("3"), song("4")),
            currentIndex = 3,
        )
        val next = QueueReducer.reduce(four, QueueIntent.Move(0, 1))
        assertEquals(listOf("2", "1", "3", "4"), next.queue.map { it.id })
        assertEquals(3, next.currentIndex)
    }

    @Test
    fun move_invalidOrSame_isNoOp() {
        assertSame(state, QueueReducer.reduce(state, QueueIntent.Move(1, 1)))
        assertSame(state, QueueReducer.reduce(state, QueueIntent.Move(0, 3)))
        assertSame(state, QueueReducer.reduce(state, QueueIntent.Move(-1, 0)))
    }

    @Test
    fun clearQueue_noCurrentOrSingle_isNoOp() {
        val noCurrent = state.copy(currentIndex = -1)
        assertSame(noCurrent, QueueReducer.reduce(noCurrent, QueueIntent.ClearQueue))
        val single = QueueUiState(queue = listOf(song("1")), currentIndex = 0)
        assertSame(single, QueueReducer.reduce(single, QueueIntent.ClearQueue))
    }

    @Test
    fun cyclePlayMode_optimisticDoubleTapAdvancesTwoSteps() {
        val once = QueueReducer.reduce(state, QueueIntent.CyclePlayMode)
        val twice = QueueReducer.reduce(once, QueueIntent.CyclePlayMode)
        assertEquals(PlayMode.SINGLE_LOOP, once.playMode)
        assertEquals(PlayMode.SHUFFLE, twice.playMode)
    }

    @Test
    fun playbackUpdated_syncsAuthoritativeState() {
        val playback = PlaybackState(
            queue = listOf(song("9")),
            index = 0,
            isPlaying = true,
            playWhenReady = true,
            isBuffering = true,
            playMode = PlayMode.SHUFFLE,
        )
        val next = QueueReducer.reduce(state, QueueIntent.PlaybackUpdated(playback))
        assertEquals(listOf("9"), next.queue.map { it.id })
        assertEquals(0, next.currentIndex)
        assertTrue(next.isPlaying)
        assertTrue(next.playWhenReady)
        assertTrue(next.isBuffering)
        assertEquals(PlayMode.SHUFFLE, next.playMode)
    }

    @Test
    fun songClicked_isNoOpUntilPlaybackEchoes() {
        assertSame(state, QueueReducer.reduce(state, QueueIntent.SongClicked(0)))
    }
}

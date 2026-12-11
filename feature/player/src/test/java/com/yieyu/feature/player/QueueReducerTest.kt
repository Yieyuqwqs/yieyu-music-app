package com.yieyu.feature.player

import com.yieyu.core.domain.model.Song
import org.junit.Assert.assertEquals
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
}

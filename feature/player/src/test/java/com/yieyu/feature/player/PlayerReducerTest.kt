package com.yieyu.feature.player

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.player.PlayMode
import com.yieyu.core.player.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerReducerTest {

    private val initial = PlayerUiState()

    @Test
    fun playbackUpdated_mapsFields() {
        val playback = PlaybackState(
            currentSong = song("1"),
            queue = listOf(song("1"), song("2")),
            index = 0,
            isPlaying = true,
            positionMs = 1_000L,
            durationMs = 10_000L,
        )

        val next = PlayerReducer.reduce(initial, PlayerIntent.PlaybackUpdated(playback))

        assertEquals("1", next.song?.id)
        assertTrue(next.isPlaying)
        assertTrue(next.hasNext)
        assertFalse(next.hasPrevious)
        assertEquals(0.1f, next.progress, 0.001f)
    }

    @Test
    fun seekPreview_keepsDraggedPosition_againstPlaybackTicks() {
        val state = initial.copy(durationMs = 10_000L, positionMs = 9_000L)

        val seeking = PlayerReducer.reduce(state, PlayerIntent.SeekPreview(3_000L))
        assertTrue(seeking.isSeeking)
        assertEquals(3_000L, seeking.displayPositionMs)

        val ticked = PlayerReducer.reduce(
            seeking,
            PlayerIntent.PlaybackUpdated(PlaybackState(positionMs = 9_500L, durationMs = 10_000L)),
        )
        assertEquals(3_000L, ticked.displayPositionMs)
    }

    @Test
    fun seekPreview_clampsToDuration() {
        val state = initial.copy(durationMs = 5_000L)
        val next = PlayerReducer.reduce(state, PlayerIntent.SeekPreview(99_000L))
        assertEquals(5_000L, next.seekProgressMs)
    }

    @Test
    fun seekCommit_appliesPositionAndUnlocks() {
        val state = initial.copy(isSeeking = true, seekProgressMs = 4_200L, durationMs = 10_000L)
        val next = PlayerReducer.reduce(state, PlayerIntent.SeekCommit(4_200L))
        assertFalse(next.isSeeking)
        assertEquals(4_200L, next.positionMs)
    }

    @Test
    fun spectrumUpdated_replacesBins() {
        val next = PlayerReducer.reduce(initial, PlayerIntent.SpectrumUpdated(floatArrayOf(0.1f, 0.9f)))
        assertEquals(2, next.spectrum.size)
    }

    @Test
    fun playbackUpdated_mapsQualityAndMode() {
        val playback = PlaybackState(quality = AudioQuality.LOSSLESS, playMode = PlayMode.SHUFFLE)
        val next = PlayerReducer.reduce(initial, PlayerIntent.PlaybackUpdated(playback))
        assertEquals(AudioQuality.LOSSLESS, next.quality)
        assertEquals(PlayMode.SHUFFLE, next.playMode)
    }

    @Test
    fun qualityChanged_updatesState() {
        val next = PlayerReducer.reduce(initial, PlayerIntent.QualityChanged(AudioQuality.STANDARD))
        assertEquals(AudioQuality.STANDARD, next.quality)
    }

    @Test
    fun gainChanged_updatesState() {
        val next = PlayerReducer.reduce(initial, PlayerIntent.GainChanged(1.6f))
        assertEquals(1.6f, next.gain, 0.001f)
    }

    @Test
    fun toggleTuning_flipsFlag() {
        val opened = PlayerReducer.reduce(initial, PlayerIntent.ToggleTuning)
        assertTrue(opened.showTuning)
        assertFalse(PlayerReducer.reduce(opened, PlayerIntent.ToggleTuning).showTuning)
    }

    private fun song(id: String) = Song(id = id, title = "title-$id", artist = "artist")
}

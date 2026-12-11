package com.yieyu.feature.player

import com.yieyu.core.domain.model.MonoMode
import com.yieyu.core.domain.model.Song
import com.yieyu.core.player.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PodcastReverseReducerTest {

    @Test
    fun balanceChanged_clampsAndSetsMono() {
        val next = PlayerReducer.reduce(
            PlayerUiState(),
            PlayerIntent.ChannelBalanceChanged(2f, MonoMode.LEFT),
        )
        assertEquals(1f, next.channelBalance, 0f)
        assertEquals(MonoMode.LEFT, next.monoMode)
    }

    @Test
    fun podcastOff_clearsBookmarksAndChapters() {
        val current = PlayerUiState(
            podcastMode = true,
            podcastBookmarks = listOf(
                com.yieyu.core.domain.model.PodcastBookmark(1000L),
            ),
            podcastChapters = listOf(
                com.yieyu.core.domain.model.PodcastChapter(0L, "一"),
            ),
        )
        val next = PlayerReducer.reduce(
            current,
            PlayerIntent.PodcastModeChanged(enabled = false, skipSilence = true),
        )
        assertEquals(false, next.podcastMode)
        assertEquals(emptyList<Any>(), next.podcastBookmarks)
        assertEquals(emptyList<Any>(), next.podcastChapters)
    }

    @Test
    fun playbackUpdated_syncsPodcastAndBalance() {
        val playback = PlaybackState(
            channelBalance = -0.5f,
            monoMode = MonoMode.RIGHT,
            podcastMode = true,
            podcastSkipSilence = false,
        )
        val next = PlayerReducer.reduce(
            PlayerUiState(),
            PlayerIntent.PlaybackUpdated(playback),
        )
        assertEquals(-0.5f, next.channelBalance, 0f)
        assertEquals(MonoMode.RIGHT, next.monoMode)
        assertEquals(true, next.podcastMode)
        assertEquals(false, next.podcastSkipSilence)
    }

    @Test
    fun reverseEnteredThenSongChangeAway_clearsOriginal() {
        val original = Song(id = "1", title = "原曲", artist = "歌手")
        val reversed = Song(id = "local:file:///rev.wav", title = "原曲（倒放）", artist = "歌手")
        var state = PlayerReducer.reduce(
            PlayerUiState(song = original),
            PlayerIntent.ReverseEntered(original),
        )
        // 切入倒放版本身：保留原曲关系
        state = PlayerReducer.reduce(
            state,
            PlayerIntent.PlaybackUpdated(PlaybackState(currentSong = reversed)),
        )
        assertEquals(original, state.reverseOriginal)
        // 手动切到别的歌：倒放关系作废
        val other = Song(id = "2", title = "别的歌", artist = "歌手")
        state = PlayerReducer.reduce(
            state,
            PlayerIntent.PlaybackUpdated(PlaybackState(currentSong = other)),
        )
        assertNull(state.reverseOriginal)
    }
}

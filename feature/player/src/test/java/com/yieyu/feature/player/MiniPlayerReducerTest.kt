package com.yieyu.feature.player

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.player.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 迷你播放器 reducer：播放状态同步（含换源标注与 hasNext 派生）、
 * 重试清错误进缓冲、控制类意图本身不改状态（等播放器回派）。
 */
class MiniPlayerReducerTest {

    private fun song(id: String) = Song(id = id, title = "歌$id", artist = "歌手")

    @Test
    fun playbackUpdated_syncsSongControlsAndSourceSwitch() {
        val playback = PlaybackState(
            currentSong = song("2"),
            queue = listOf(song("1"), song("2"), song("3")),
            index = 1,
            isPlaying = false,
            playWhenReady = true,
            isBuffering = true,
            durationMs = 200_000L,
            speed = 1.5f,
            error = null,
            actualSource = MusicPlatform.KUWO,
        )
        val next = MiniPlayerReducer.reduce(
            MiniPlayerUiState(),
            MiniPlayerIntent.PlaybackUpdated(playback),
        )
        assertEquals("2", next.song?.id)
        assertEquals(false, next.isPlaying)
        assertTrue(next.playWhenReady)
        assertTrue(next.isBuffering)
        assertTrue(next.hasNext)
        assertTrue(next.hasPrevious)
        assertEquals(200_000L, next.durationMs)
        assertEquals(1.5f, next.speed, 0f)
        // 换源如实标注：实际来源透传，不冒充歌曲原平台
        assertEquals(MusicPlatform.KUWO, next.actualSource)
    }

    @Test
    fun retry_clearsErrorAndShowsBuffering() {
        val failed = MiniPlayerUiState(song = song("1"), error = "取链失败")
        val next = MiniPlayerReducer.reduce(failed, MiniPlayerIntent.Retry)
        assertNull(next.error)
        assertTrue(next.isBuffering)
        assertEquals("1", next.song?.id)
    }

    @Test
    fun controlIntents_areNoOpsUntilPlaybackEchoes() {
        val state = MiniPlayerUiState(song = song("1"), isPlaying = true)
        assertSame(state, MiniPlayerReducer.reduce(state, MiniPlayerIntent.TogglePlay))
        assertSame(state, MiniPlayerReducer.reduce(state, MiniPlayerIntent.Next))
        assertSame(state, MiniPlayerReducer.reduce(state, MiniPlayerIntent.Previous))
    }
}

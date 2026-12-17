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
        // 列表循环下第一首的上一首绕到最后一首，按钮可用
        assertTrue(next.hasPrevious)
        assertEquals(0.1f, next.progress, 0.001f)
    }

    @Test
    fun seekCommit_appliesPositionClampedToDuration() {
        val state = initial.copy(durationMs = 10_000L)
        val next = PlayerReducer.reduce(state, PlayerIntent.SeekCommit(99_000L))
        assertEquals(10_000L, next.positionMs)
    }

    @Test
    fun playerUiState_hasNoSpectrumField() {
        // 频谱是 20fps 的高频数据，已经移出 UiState（单独 StateFlow，只给 SpectrumBars 订阅）。
        // 这里用反射守住这个约定：谁再把频谱塞回 UiState，这条测试就会红。
        val hasSpectrum = PlayerUiState::class.java.declaredFields.any { it.name == "spectrum" }
        assertFalse("频谱不应回到 PlayerUiState：整页 20fps 重组的代价太大", hasSpectrum)
    }

    @Test
    fun playbackUpdated_mapsQualityAndMode() {
        val playback = PlaybackState(quality = AudioQuality.FLAC, playMode = PlayMode.SHUFFLE)
        val next = PlayerReducer.reduce(initial, PlayerIntent.PlaybackUpdated(playback))
        assertEquals(AudioQuality.FLAC, next.quality)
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

    @Test
    fun lyricLoaded_staleSong_isIgnored() {
        val state = initial.copy(song = song("2"))
        val lyric = com.yieyu.core.domain.model.Lyric(
            listOf(com.yieyu.core.domain.model.LyricLine(0L, "old")),
        )
        val next = PlayerReducer.reduce(
            state,
            PlayerIntent.LyricLoaded("NETEASE|1", lyric),
        )
        assertTrue(next.lyric.lines.isEmpty())
        val accepted = PlayerReducer.reduce(
            state,
            PlayerIntent.LyricLoaded("NETEASE|2", lyric),
        )
        assertEquals(1, accepted.lyric.lines.size)
    }

    @Test
    fun playbackUpdated_songChange_followsNewSongPosition() {
        val state = initial.copy(
            song = song("1"),
            positionMs = 9_000L,
            durationMs = 10_000L,
        )
        val next = PlayerReducer.reduce(
            state,
            PlayerIntent.PlaybackUpdated(
                PlaybackState(currentSong = song("2"), positionMs = 0L, durationMs = 5_000L),
            ),
        )
        assertEquals(0L, next.positionMs)
        assertEquals(5_000L, next.durationMs)
    }

    @Test
    fun cyclePlayMode_advancesOptimistically() {
        val once = PlayerReducer.reduce(initial, PlayerIntent.CyclePlayMode)
        val twice = PlayerReducer.reduce(once, PlayerIntent.CyclePlayMode)
        assertEquals(PlayMode.SINGLE_LOOP, once.playMode)
        assertEquals(PlayMode.SHUFFLE, twice.playMode)
    }

    @Test
    fun resetEqGains_clearsEnabledAndHighlight() {
        val state = initial.copy(
            eqEnabled = true,
            eqPreset = EqPreset.BASS,
            eqCustomName = "mine",
        )
        val next = PlayerReducer.reduce(state, PlayerIntent.ResetEqGains)
        assertFalse(next.eqEnabled)
        assertEquals(EqPreset.OFF, next.eqPreset)
        assertEquals(null, next.eqCustomName)
    }

    @Test
    fun playbackUpdated_mapsPlayWhenReadyAndActualQuality() {
        val next = PlayerReducer.reduce(
            initial,
            PlayerIntent.PlaybackUpdated(
                PlaybackState(
                    isPlaying = false,
                    playWhenReady = true,
                    isBuffering = true,
                    quality = AudioQuality.FLAC,
                    actualQuality = AudioQuality.HIGH,
                ),
            ),
        )
        assertTrue(next.playWhenReady)
        assertEquals(AudioQuality.HIGH, next.actualQuality)
    }

    @Test
    fun playbackUpdated_songChange_clearsOldLyric() {
        val oldLyric = com.yieyu.core.domain.model.Lyric(
            listOf(com.yieyu.core.domain.model.LyricLine(0L, "旧歌词")),
        )
        val state = initial.copy(song = song("1"), lyric = oldLyric)
        val sameSong = PlayerReducer.reduce(
            state,
            PlayerIntent.PlaybackUpdated(PlaybackState(currentSong = song("1"))),
        )
        assertEquals(oldLyric, sameSong.lyric)
        val next = PlayerReducer.reduce(
            state,
            PlayerIntent.PlaybackUpdated(PlaybackState(currentSong = song("2"))),
        )
        assertTrue(next.lyric.lines.isEmpty())
    }

    @Test
    fun lyricLoaded_earlyArrival_stashedThenAppliedOnSongChange() {
        val lyric = com.yieyu.core.domain.model.Lyric(
            listOf(com.yieyu.core.domain.model.LyricLine(0L, "新歌词")),
        )
        val state = initial.copy(song = song("1"))
        val stashed = PlayerReducer.reduce(
            state,
            PlayerIntent.LyricLoaded("NETEASE|2", lyric),
        )
        // 还没切过去：不渲染早到歌词，只暂存
        assertTrue(stashed.lyric.lines.isEmpty())
        assertEquals(lyric, stashed.pendingLyric?.lyric)
        val applied = PlayerReducer.reduce(
            stashed,
            PlayerIntent.PlaybackUpdated(PlaybackState(currentSong = song("2"))),
        )
        assertEquals(lyric, applied.lyric)
        assertEquals(null, applied.pendingLyric)
    }

    @Test
    fun pendingLyric_droppedWhenSwitchingElsewhere() {
        val lyric = com.yieyu.core.domain.model.Lyric(
            listOf(com.yieyu.core.domain.model.LyricLine(0L, "暂存歌词")),
        )
        val stashed = PlayerReducer.reduce(
            initial.copy(song = song("1")),
            PlayerIntent.LyricLoaded("NETEASE|2", lyric),
        )
        val next = PlayerReducer.reduce(
            stashed,
            PlayerIntent.PlaybackUpdated(PlaybackState(currentSong = song("3"))),
        )
        assertTrue(next.lyric.lines.isEmpty())
        assertEquals(null, next.pendingLyric)
    }

    private fun song(id: String) = Song(id = id, title = "title-$id", artist = "artist")
}

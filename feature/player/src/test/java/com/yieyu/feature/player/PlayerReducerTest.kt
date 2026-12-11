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
    fun playbackUpdated_carriesLosslessLabel_toPanel() {
        // 这一栏是用户唯一能看见"标称无损到底真不真"的地方：
        // 漏映射就等于"按钮做出来了但没接数据"，上一轮刚踩过这个坑。
        val playback = PlaybackState(
            currentSong = song("1"),
            losslessLabel = "大概率真无损 · 92 分（内容到 20.1k）",
        )

        val next = PlayerReducer.reduce(initial, PlayerIntent.PlaybackUpdated(playback))

        assertEquals("大概率真无损 · 92 分（内容到 20.1k）", next.losslessLabel)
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
    fun playbackUpdated_songChange_resetsSeeking() {
        val seeking = initial.copy(
            song = song("1"),
            isSeeking = true,
            seekProgressMs = 9_000L,
            durationMs = 10_000L,
        )
        val next = PlayerReducer.reduce(
            seeking,
            PlayerIntent.PlaybackUpdated(
                PlaybackState(currentSong = song("2"), positionMs = 0L, durationMs = 5_000L),
            ),
        )
        assertFalse(next.isSeeking)
        assertEquals(0L, next.seekProgressMs)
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

    private fun song(id: String) = Song(id = id, title = "title-$id", artist = "artist")
}

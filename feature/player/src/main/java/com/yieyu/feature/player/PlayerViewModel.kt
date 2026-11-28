package com.yieyu.feature.player

import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.usecase.GetLyricUseCase
import com.yieyu.core.mvi.MviViewModel
import com.yieyu.core.mvi.Reducer
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

@HiltViewModel
class PlayerViewModel @Inject constructor(
    private val player: MusicPlayer,
    private val getLyric: GetLyricUseCase,
) : MviViewModel<PlayerUiState, PlayerIntent, PlayerEffect>(PlayerUiState()) {

    override val reducer: Reducer<PlayerUiState, PlayerIntent> = PlayerReducer

    /** 已经拉过歌词的歌曲 id，避免每 500ms tick 重复请求 */
    private var lyricSongId: String? = null

    init {
        viewModelScope.launch {
            player.state.collect { dispatch(PlayerIntent.PlaybackUpdated(it)) }
        }
        viewModelScope.launch {
            player.spectrum.collect { dispatch(PlayerIntent.SpectrumUpdated(it)) }
        }
    }

    override suspend fun process(intent: PlayerIntent) {
        when (intent) {
            PlayerIntent.TogglePlay -> player.toggle()
            PlayerIntent.Next -> player.next()
            PlayerIntent.Previous -> player.previous()
            is PlayerIntent.SeekCommit -> player.seekTo(intent.positionMs)
            is PlayerIntent.PlaybackUpdated -> syncLyric(intent.playback.currentSong)
            PlayerIntent.CyclePlayMode -> player.setPlayMode(currentState().playMode.next())
            is PlayerIntent.QualityChanged -> player.setQuality(intent.quality)
            is PlayerIntent.GainChanged -> player.setGain(intent.gain)
            else -> Unit
        }
    }

    private suspend fun syncLyric(song: Song?) {
        if (song?.id == lyricSongId) return
        lyricSongId = song?.id

        // 切歌先清空，避免旧歌词串台
        dispatch(PlayerIntent.LyricLoaded(Lyric.EMPTY))
        if (song == null) return

        getLyric(song.id)
            .onSuccess { dispatch(PlayerIntent.LyricLoaded(it)) }
            .onFailure { sendEffect(PlayerEffect.ShowMessage("歌词加载失败")) }
    }
}

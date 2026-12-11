package com.yieyu.feature.player

import androidx.lifecycle.viewModelScope
import com.yieyu.core.mvi.MviViewModel
import com.yieyu.core.mvi.Reducer
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.NowPlayingLyric
import com.yieyu.core.player.NowPlayingLyricStore
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

@HiltViewModel
class MiniPlayerViewModel @Inject constructor(
    private val player: MusicPlayer,
    lyricStore: NowPlayingLyricStore,
) : MviViewModel<MiniPlayerUiState, MiniPlayerIntent, MiniPlayerEffect>(MiniPlayerUiState()) {

    override val reducer: Reducer<MiniPlayerUiState, MiniPlayerIntent> = MiniPlayerReducer

    /** 逐 tick 进度独立流：只有 MiniPlayer 进度线叶子收集，整条不跟着重组 */
    val positionMs: kotlinx.coroutines.flow.StateFlow<Long> = player.positionMs

    /**
     * 当前曲歌词快照：与播放页/桌面歌词共用 [NowPlayingLyricStore] 一份，
     * 不为迷你条再拉一遍接口。只在切歌/歌词到/失败时变化，
     * 逐行跟随由歌词行叶子读单一时钟算，不进 UiState 驱动整条重组。
     */
    val lyricSnapshot: kotlinx.coroutines.flow.StateFlow<NowPlayingLyric> =
        lyricStore.snapshot

    init {
        viewModelScope.launch {
            player.state.collect { dispatch(MiniPlayerIntent.PlaybackUpdated(it)) }
        }
    }

    override suspend fun process(intent: MiniPlayerIntent) {
        when (intent) {
            MiniPlayerIntent.TogglePlay -> player.toggle()
            MiniPlayerIntent.Next -> player.next()
            MiniPlayerIntent.Previous -> player.previous()
            MiniPlayerIntent.Retry -> player.retryCurrent()
            else -> Unit
        }
    }
}

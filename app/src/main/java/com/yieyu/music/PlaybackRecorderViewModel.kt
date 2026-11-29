package com.yieyu.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 播放记录器：没有界面，只在根布局里挂一次。
 *
 * 为什么不写在歌单页里：歌单页不开着的时候，用户照样在听歌，
 * "最近播放"应该照记不误。放在根布局才能覆盖全 App 的播放行为。
 *
 * 只在**歌变化**时记一条，不按状态发射次数记——否则暂停/继续、进度更新都会刷一遍记录。
 */
@HiltViewModel
class PlaybackRecorderViewModel @Inject constructor(
    player: MusicPlayer,
    private val library: LibraryRepository,
) : ViewModel() {

    private var lastRecordedId: String? = null

    init {
        viewModelScope.launch {
            player.state
                .map { it.currentSong }
                .distinctUntilChanged()
                .collect { song ->
                    val id = song?.id ?: return@collect
                    if (id == lastRecordedId) return@collect
                    lastRecordedId = id
                    library.recordPlayed(song)
                }
        }
    }
}

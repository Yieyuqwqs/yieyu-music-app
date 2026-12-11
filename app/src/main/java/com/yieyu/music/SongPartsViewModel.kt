package com.yieyu.music

import androidx.lifecycle.ViewModel
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPart
import com.yieyu.core.domain.repository.SongPartsRepository
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/**
 * 歌曲菜单「选择分P」的接线（哔哩多P视频）：各列表共用一份，
 * 不必每个页面 VM 都重复注入分P仓库。点选一P以全部分P为队列
 * 从该P开始连播，与哔哩站内多P连播一致。
 */
@HiltViewModel
class SongPartsViewModel @Inject constructor(
    private val partsRepository: SongPartsRepository,
    private val player: MusicPlayer,
) : ViewModel() {

    suspend fun parts(song: Song): List<SongPart> = partsRepository.parts(song)

    fun playPart(part: SongPart, parts: List<SongPart>) {
        player.play(part.song, parts.map { it.song })
    }
}

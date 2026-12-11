package com.yieyu.music

import androidx.lifecycle.ViewModel
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.domain.repository.isLocalFile
import com.yieyu.core.domain.usecase.CrossSourceFinder
import com.yieyu.core.domain.util.CrossSourceCandidate
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/**
 * 歌曲菜单「换源」的接线（跨平台同曲）：各列表共用一份，
 * 与 [SongPartsViewModel] 同构。候选判定走 domain 的
 * [CrossSourceFinder]（与播放失败自动换源同一标准）。
 *
 * 点选语义：菜单歌曲正是当前曲 → 原地替换保队列保进度；
 * 不是当前曲 → 以候选版本开始播放（单曲队列）。
 */
@HiltViewModel
class CrossSourceViewModel @Inject constructor(
    musicRepository: MusicRepository,
    private val player: MusicPlayer,
) : ViewModel() {

    private val finder = CrossSourceFinder { platform, keyword ->
        musicRepository.search(keyword, page = 1, pageSize = 20, platform = platform)
    }

    suspend fun candidates(song: Song): List<CrossSourceCandidate> {
        val result = finder.find(song)
        if (result.candidates.isEmpty() &&
            result.failedPlatforms.isNotEmpty() &&
            result.failedPlatforms.size == result.searchedPlatforms.size
        ) {
            // 全部平台搜索都失败 ≠ 没匹配到，原因要如实区分
            throw IllegalStateException(
                "其他平台搜索都失败了（${result.failedPlatforms.joinToString("、") { it.label }}），检查网络后再试",
            )
        }
        return result.candidates
    }

    fun playCandidate(original: Song, candidate: CrossSourceCandidate) {
        val current = player.state.value.currentSong
        val isCurrent = current != null &&
            current.source == original.source && current.id == original.id
        if (isCurrent) {
            player.replaceCurrent(candidate.song)
        } else {
            player.play(candidate.song)
        }
    }

    companion object {
        /** 本地文件/无歌名没法跨平台匹配，菜单不给换源入口（不给假入口） */
        fun canCrossSource(song: Song): Boolean =
            !song.isLocalFile() && song.title.isNotBlank()
    }
}

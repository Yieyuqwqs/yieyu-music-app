package com.yieyu.music

import androidx.lifecycle.ViewModel
import com.yieyu.core.domain.model.DownloadTask
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.PlaybackState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

@HiltViewModel
class DownloadViewModel @Inject constructor(
    private val downloads: DownloadRepository,
    private val player: MusicPlayer,
    private val favorites: FavoriteRepository,
) : ViewModel() {

    /** 列表高亮用；界面 map+distinct 后再收集，position 跳动不重组整页 */
    val playbackState: StateFlow<PlaybackState> = player.state

    val tasks: StateFlow<List<DownloadTask>> = downloads.tasks

    val dirLabel: StateFlow<String?> = downloads.targetDirLabel

    fun hasTargetDir(): Boolean = downloads.hasTargetDir

    fun setTargetDir(treeUri: String?, label: String?) = downloads.setTargetDir(treeUri, label)

    fun pause(id: String) = downloads.pause(id)

    fun resume(id: String) = downloads.resume(id)

    fun remove(id: String) = downloads.remove(id)

    fun clearFinished() = downloads.clearFinished()

    fun playNext(song: Song) = player.playNext(song)

    fun enqueue(song: Song) = player.enqueue(song)

    fun isFavorite(song: Song): Boolean = favorites.isFavorite(song)

    fun toggleFavorite(song: Song) = favorites.toggle(song)

    /**
     * 撤销移除：按原任务档位重新入队（不是当前下载音质偏好，撤销应该
     * 回到移除前的样子）。已完成的文件还在目录里时 enqueue 会跳过已存在的，
     * 所以撤销对已完成项可能只是把任务找不回来——界面文案按这个事实写。
     */
    fun restore(song: Song, quality: com.yieyu.core.domain.model.AudioQuality) {
        downloads.enqueue(listOf(song), quality)
    }
}

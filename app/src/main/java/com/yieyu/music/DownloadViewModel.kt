package com.yieyu.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.DownloadTask
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.DownloadedFileInfo
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.PlaybackState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class DownloadViewModel @Inject constructor(
    private val downloads: DownloadRepository,
    private val player: MusicPlayer,
    private val favorites: FavoriteRepository,
    /** 智能离线缓存引擎（下载页「智能缓存」板块用） */
    val smartCache: SmartCacheManager,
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

    /** 真实文件状态（taskId → 信息）；查 SAF 目录是 IO，异步刷新不卡列表 */
    private val _fileInfos = MutableStateFlow<Map<String, DownloadedFileInfo>>(emptyMap())
    val fileInfos: StateFlow<Map<String, DownloadedFileInfo>> = _fileInfos.asStateFlow()

    fun refreshFileInfos() {
        viewModelScope.launch {
            _fileInfos.value = withContext(Dispatchers.IO) {
                runCatching { downloads.downloadedFiles() }
                    .getOrDefault(emptyList())
                    .associateBy { it.taskId }
            }
        }
    }

    /** 批量删文件（只删已完成/失败，见仓库层保护）；结果数回调给界面提示 */
    fun deleteFiles(ids: Collection<String>, onResult: (Int) -> Unit) {
        viewModelScope.launch {
            val deleted = withContext(Dispatchers.IO) {
                runCatching { downloads.deleteDownloadFiles(ids) }.getOrDefault(0)
            }
            refreshFileInfos()
            onResult(deleted)
        }
    }
}

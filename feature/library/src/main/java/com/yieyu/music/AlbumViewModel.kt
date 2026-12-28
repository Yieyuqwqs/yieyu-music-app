package com.yieyu.music

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.AlbumDetail
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.CatalogRepository
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.PlaybackState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.yieyu.core.domain.util.catching
import com.yieyu.core.domain.util.DownloadQueueMessage

@HiltViewModel
class AlbumViewModel @Inject constructor(
    private val catalog: CatalogRepository,
    private val player: MusicPlayer,
    private val downloads: DownloadRepository,
    private val favorites: FavoriteRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    // 监听导航 id 流而不是捕获一次 val：singleTop 复用 ViewModel 换 id 时也要重新加载
    private val albumIdFlow: StateFlow<String> = savedStateHandle.getStateFlow(ARG_ID, "")
    private val platformFlow: StateFlow<String> = savedStateHandle.getStateFlow(ARG_PLATFORM, "")
    private val nameFlow: StateFlow<String> = savedStateHandle.getStateFlow(ARG_NAME, "")
    val albumId: String get() = albumIdFlow.value

    data class State(
        val loading: Boolean = true,
        val album: AlbumDetail? = null,
        val error: String? = null,
        /** 已收藏歌曲的「平台:id」集合，行尾红心状态 */
        val favoriteKeys: Set<String> = emptySet(),
        /** 一次性提示（下载结果等），界面用 Snackbar 展示后 consumeMessage 清掉 */
        val message: String? = null,
        val messageSeq: Long = 0L,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** 列表高亮用；界面 map+distinct 后再收集，position 跳动不重组整页 */
    val playbackState: StateFlow<PlaybackState> = player.state

    /** 上次选择的下载音质（与设置页默认音质同一份），菜单音质板块高亮它 */
    val downloadQuality: StateFlow<AudioQuality> = downloads.downloadQuality

    private var loadJob: Job? = null

    init {
        viewModelScope.launch {
            // id/平台/名字任一变化都重拉（singleTop 复用换专辑时不能停在旧页）
            kotlinx.coroutines.flow.combine(albumIdFlow, platformFlow, nameFlow) { a, b, c ->
                Triple(a, b, c)
            }.distinctUntilChanged().collect { load() }
        }
    }

    fun load() {
        val id = albumId
        val platform = MusicPlatform.entries
            .firstOrNull { it.apiValue == platformFlow.value } ?: MusicPlatform.NETEASE
        val name = nameFlow.value
        // 连点重试/换 id：取消上一次，旧请求回来也不能覆盖新状态
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            val album = catching { catalog.album(platform, id, name) }.getOrNull()
            ensureActive()
            _state.update {
                it.copy(
                    loading = false,
                    album = album,
                    error = "专辑加载失败".takeIf { album == null },
                    favoriteKeys = album?.songs.orEmpty()
                        .filter { favorites.isFavorite(it) }
                        .map { "${it.source.name}:${it.id}" }.toSet(),
                )
            }
        }
    }

    fun play(song: Song) {
        val songs = _state.value.album?.songs.orEmpty()
        songs.isEmpty().takeIf { it }?.let { _ -> return }
        player.play(song, songs)
    }

    fun playAll() {
        val songs = _state.value.album?.songs.orEmpty()
        songs.firstOrNull()?.let { player.play(it, songs) }
    }

    fun toggleFavorite(song: Song) {
        favorites.toggle(song)
        _state.update { state ->
            val key = "${song.source.name}:${song.id}"
            state.copy(
                favoriteKeys = (state.favoriteKeys + key)
                    .takeIf { favorites.isFavorite(song) }
                    ?: (state.favoriteKeys - key),
            )
        }
    }

    fun playNext(song: Song) = player.playNext(song)

    fun enqueue(song: Song) = player.enqueue(song)

    /** 单曲下载（菜单里点）：结果走 message 提示，不静默 */
    fun download(song: Song, quality: AudioQuality) {
        val added = catching { downloads.enqueueRememberingQuality(listOf(song), quality) }.getOrElse { error ->
            showMessage("加入下载队列失败：${error.message ?: "未知错误"}")
            return
        }
        showMessage(DownloadQueueMessage.single(added, quality.label))
    }

    /** 整张专辑加入下载队列；added 数要报给用户，以前点了毫无反馈 */
    fun downloadAll() {
        val songs = _state.value.album?.songs.orEmpty()
        songs.isEmpty().takeIf { it }?.let { _ -> return }
        val added = catching { downloads.enqueue(songs) }.getOrElse { error ->
            showMessage("加入下载队列失败：${error.message ?: "未知错误"}")
            return
        }
        showMessage(
            DownloadQueueMessage.batch(added),
        )
    }

    private fun showMessage(text: String) {
        _state.update { it.copy(message = text, messageSeq = it.messageSeq + 1) }
    }

    /** 只清掉序号对应的那条消息，旧计时器不会把新消息提前清掉 */
    fun consumeMessage(seq: Long) {
        _state.update { state ->
            state.takeIf { it.messageSeq == seq }?.copy(message = null) ?: state
        }
    }


    companion object {
        const val ARG_PLATFORM = "platform"
        const val ARG_ID = "albumId"
        const val ARG_NAME = "name"
    }
}

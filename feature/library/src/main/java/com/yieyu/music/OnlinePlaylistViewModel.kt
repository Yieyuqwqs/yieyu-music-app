package com.yieyu.music

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.OnlinePlaylist
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.CatalogRepository
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.PlaybackState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.yieyu.core.ui.identityKey
import com.yieyu.core.domain.util.catching
import com.yieyu.core.domain.util.DownloadQueueMessage

/** 在线歌单详情。分页：一个 200 首的歌单要翻 4 页，每页 50 首（实测批量详情接口的上限）。「整单存进
 * 我的歌单」会先把剩余页拉完再存，否则用户以为存了 200 首，其实只存了 50。 */
@HiltViewModel
class OnlinePlaylistViewModel @Inject constructor(
    private val catalog: CatalogRepository,
    private val library: LibraryRepository,
    private val player: MusicPlayer,
    private val downloads: DownloadRepository,
    private val favorites: FavoriteRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    // 监听导航 id 流而不是捕获一次 val：singleTop 复用 ViewModel 换 id 时也要重新加载
    private val playlistIdFlow: StateFlow<String> = savedStateHandle.getStateFlow(ARG_ID, "")
    val playlistId: String get() = playlistIdFlow.value

    data class State(
        val loading: Boolean = true,
        val header: OnlinePlaylist? = null,
        val songs: List<Song> = emptyList(),
        val hasMore: Boolean = false,
        val loadingMore: Boolean = false,
        val saving: Boolean = false,
        val error: String? = null,
        val message: String? = null,
        /** 消息序号：同文案连发两次也能重置消失计时 */
        val messageSeq: Long = 0L,
        /** 已收藏歌曲的「平台:id」集合，菜单里收藏/取消收藏的文案靠它 */
        val favoriteKeys: Set<String> = emptySet(),
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** 列表高亮用；界面 map+distinct 后再收集，position 跳动不重组整页 */
    val playbackState: StateFlow<PlaybackState> = player.state

    /** 上次选择的下载音质（与设置页默认音质同一份），菜单音质板块高亮它 */
    val downloadQuality: StateFlow<AudioQuality> = downloads.downloadQuality

    private var loadJob: Job? = null
    private var loadMoreJob: Job? = null
    private var saveJob: Job? = null

    /** saving 期间到来的 load 请求（换歌单 id/手动重试）：存完补拉，不丢弃 */
    private var pendingLoad = false

    /** 已从接口拉到的原始条数（分页 offset 用它，去重后的列表长度会让 offset 错位） */
    private var fetchedCount: Int = 0

    init {
        viewModelScope.launch {
            playlistIdFlow.collect { load() }
        }
    }

    fun load() {
        // 保存中不能打断补页（fetchedCount 共用），但请求要记住：
        // singleTop 换 id 时丢弃这次 load 会让新歌单永远停在旧内容
        pendingLoad = _state.value.saving
        pendingLoad.takeIf { it }?.let { _ -> return }
        val id = playlistId
        loadJob?.cancel()
        loadMoreJob?.cancel()
        fetchedCount = 0
        _state.update {
            it.copy(loading = true, loadingMore = false, error = null, songs = emptyList())
        }
        loadJob = viewModelScope.launch {
            val header = catching { catalog.playlist(id) }.getOrNull()
            val page = catching { catalog.playlistSongs(id, 0, PAGE_SIZE) }.getOrNull()
            ensureActive()
            // 歌曲页失败不能伪装成空歌单：给错误态和重试入口（header 保留展示）
            val loadedPage = page ?: run {
                _state.update {
                    it.copy(
                        loading = false,
                        header = header ?: it.header,
                        error = "歌单加载失败，检查网络后重试",
                    )
                }
                return@launch
            }
            fetchedCount = loadedPage.songs.size
            _state.update {
                it.copy(
                    loading = false,
                    header = header,
                    songs = loadedPage.songs.distinctBy { song -> song.identityKey() },
                    hasMore = loadedPage.hasMore,
                    favoriteKeys = favoriteKeysOf(loadedPage.songs),
                )
            }
        }
    }

    fun loadMore() {
        var accepted = false
        _state.update { state ->
            state.takeIf {
                it.hasMore && !it.loading && !it.loadingMore && !it.saving
            }?.also { accepted = true }?.copy(loadingMore = true) ?: state
        }
        accepted.takeUnless { it }?.let { _ -> return }
        val id = playlistId
        val offset = fetchedCount
        loadMoreJob = viewModelScope.launch {
            val page = catching { catalog.playlistSongs(id, offset, PAGE_SIZE) }.getOrNull()
            ensureActive()
            // 失败保留 hasMore，按钮还在，用户手动重试；不静默当成「没有更多了」
            val loadedPage = page ?: run {
                _state.update { it.copy(loadingMore = false) }
                showMessage("加载更多失败，点此重试")
                return@launch
            }
            fetchedCount += loadedPage.songs.size
            _state.update {
                it.copy(
                    loadingMore = false,
                    songs = (it.songs + loadedPage.songs)
                        .distinctBy { song -> song.identityKey() },
                    hasMore = loadedPage.hasMore,
                    favoriteKeys = favoriteKeysOf(it.songs + loadedPage.songs),
                )
            }
        }
    }

    fun play(song: Song) {
        val songs = _state.value.songs
        songs.isEmpty().takeIf { it }?.let { _ -> return }
        player.play(song, songs)
    }

    fun playAll() {
        val songs = _state.value.songs
        songs.firstOrNull()?.let { player.play(it, songs) }
    }

    fun playNext(song: Song) = player.playNext(song)

    fun enqueue(song: Song) = player.enqueue(song)

    fun toggleFavorite(song: Song) {
        favorites.toggle(song)
        _state.update { state ->
            val key = song.identityKey()
            state.copy(
                favoriteKeys = (state.favoriteKeys + key)
                    .takeIf { favorites.isFavorite(song) }
                    ?: (state.favoriteKeys - key),
            )
        }
    }

    /** 单曲下载（菜单里点）：结果走 message 提示，不静默 */
    fun download(song: Song, quality: AudioQuality) {
        val added = catching { downloads.enqueueRememberingQuality(listOf(song), quality) }.getOrElse { error ->
            showMessage("加入下载队列失败：${error.message ?: "未知错误"}")
            return
        }
        showMessage(DownloadQueueMessage.single(added, quality.label))
    }

    private fun favoriteKeysOf(songs: List<Song>): Set<String> =
        songs.filter { favorites.isFavorite(it) }.map { it.identityKey() }.toSet()

    /** 整单存进自己的歌单：先补齐剩余页，再一次性批量写入。名称沿用在线歌单名；已存在同名歌单时不合并，
     * 直接再建一个（合并会让"我刚存的"变成两份混在一起）。 */
    fun saveToLibrary() {
        var accepted = false
        _state.update {
            when {
                it.saving || it.loading || it.loadingMore -> it
                it.songs.isEmpty() -> it.copy(
                    message = "这个歌单还没有歌曲",
                    messageSeq = it.messageSeq + 1,
                )
                else -> {
                    accepted = true
                    it.copy(saving = true)
                }
            }
        }
        accepted.takeUnless { it }?.let { _ -> return }
        val id = playlistId
        val snapshot = _state.value
        saveJob = viewModelScope.launch {
            try {
                val all = snapshot.songs.toMutableList()
                var hasMore = snapshot.hasMore
                var guard = 0
                var fetchFailed = false
                while (hasMore && guard < MAX_AUTO_PAGES) {
                    guard++
                    val page = catching {
                        catalog.playlistSongs(id, fetchedCount, PAGE_SIZE)
                    }.getOrNull()
                    // 两道同为 break 的护栏合并：失败标记与 hasMore 各按原条件落
                    if (page == null || page.songs.isEmpty()) {
                        fetchFailed = page == null
                        hasMore = page?.let { false } ?: hasMore
                        break
                    }
                    fetchedCount += page.songs.size
                    all += page.songs
                    hasMore = page.hasMore
                    val merged = all.distinctBy { song -> song.identityKey() }
                    _state.update { it.copy(songs = merged, hasMore = hasMore) }
                }
                ensureActive()
                fetchFailed.takeIf { it }?.let { _ ->
                    showMessage("补齐歌曲失败，未保存，检查网络后重试")
                    return@launch
                }

                val name = snapshot.header?.name?.takeIf { it.isNotBlank() } ?: "在线歌单"
                val created = library.createPlaylist(name) ?: run {
                    showMessage("创建歌单失败")
                    return@launch
                }
                val distinct = all.distinctBy { song -> song.identityKey() }
                val added = library.addAllToPlaylist(created.id, distinct)
                showMessage(
                    "歌单太长，只存了已拉到的 $added 首（共 ${snapshot.header?.trackCount ?: "?"} 首）"
                        .takeIf { hasMore }
                        ?: "已存为「${created.name}」$added 首",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage("保存失败：${e.message ?: "未知错误"}")
            } finally {
                _state.update { it.copy(saving = false) }
                // 补拉 saving 期间被挡下的 load（读此刻的 playlistId，
                // 换 id 的请求自然拉新歌单）；load() 会清掉 pending 标志
                pendingLoad.takeIf { it }?.let { load() }
            }
        }
    }

    /** 整单加入下载队列（已存在的会被跳过，不重复下载） */
    fun downloadAll() {
        val songs = _state.value.songs
        songs.isEmpty().takeIf { it }?.let { _ ->
            showMessage("这个歌单还没有歌曲")
            return
        }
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
        const val ARG_ID = "onlinePlaylistId"
        const val PAGE_SIZE = 50

        /** 自动补页的上限：防止接口 hasMore 一直为 true 时无限翻 */
        private const val MAX_AUTO_PAGES = 20
    }
}

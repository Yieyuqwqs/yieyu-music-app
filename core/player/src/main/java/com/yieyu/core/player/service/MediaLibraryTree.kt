package com.yieyu.core.player.service

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.player.MusicPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Android Auto / MediaBrowser 的媒体浏览树 + 点播拦截。
 *
 * 树形结构（只有两层，车机上越浅越好）：
 * ```
 * root
 * ├─ favorites          收藏（我喜欢的）
 * ├─ playlists          我的歌单
 * │   └─ playlist|<id>  某个自建歌单
 * └─ recents            最近播放
 * ```
 * 搜索不挂在树上，走 MediaLibrarySession 的 onSearch/onGetSearchResult
 * （车机键盘/语音搜索都进这里），平台用全局设置里的当前平台，
 * 与 App 内搜索页的默认行为一致。
 *
 * ## mediaId 编码
 * 歌曲条目的 mediaId 把「它属于哪个列表」一起编进去：
 * `song|<context>|<index>|<platform>|<encodedSongId>`，
 * context 为 `fav` / `rec` / `pl:<encodedPlaylistId>` / `search:<encodedQuery>`。
 * 这样点播时能把**整个列表**还原成队列（车机点一首、上下首能继续切），
 * 而不是只播孤零零一首。列表在浏览后被改过（删歌/重排）时按
 * 平台+id 在当前列表里重新定位，定位不到就用条目自带 metadata 拼一首兜底，
 * 绝不因为列表变了就播错歌或无反应。
 *
 * ## 点播为什么要拦截 onAddMediaItems/onSetMediaItems
 * 队列的真相在引擎（[MusicPlayer.setQueue]：解析首曲直链、落盘、状态同步、
 * 预取/封面预热都在里面）。若让会话把浏览条目原样塞给 ExoPlayer，
 * 引擎的 state.queue 与 Exo 队列会对不上（transition 按下标取歌会串歌）。
 * 所以这里拦截：先用现有队列逻辑起播，再把**引擎格式**的整队条目
 * （mediaId=`下标|平台|id`、uri=`yieyu://song/...` 懒解析协议，
 * 与 ExoMusicPlayer.toMediaItem 同格式）返回给会话。
 * 会话随后对 Exo 的 setMediaItems 与引擎异步落地的队列是同一份，
 * 下标/当前曲一致，不会串；引擎落地时会再 set 一次带首曲直链的版本，
 * 代价是起播瞬间多一次 prepare（位置本就在 0，无感知）。
 * 注意：这里只复制条目格式，不改引擎的 metadata 写入策略。
 */
class YieyuLibraryCallback(
    private val player: MusicPlayer,
    private val library: LibraryRepository,
    private val musicRepository: MusicRepository,
    private val scope: CoroutineScope,
) : MediaLibraryService.MediaLibrarySession.Callback {

    /** 最近一次搜索结果（query -> 结果）。只留一份：车机同一时刻只有一个搜索页 */
    @Volatile
    private var searchCache: Pair<String, List<Song>>? = null

    /** 订阅了 children 变化的浏览器：parentId -> (controller -> 上次通知时的指纹) */
    private val subscribers =
        mutableMapOf<String, MutableMap<MediaSession.ControllerInfo, String>>()

    // ---------------------------------------------------------------- 连接

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult {
        // 回调发生时新 controller 还没计入 connectedControllers，+1 是本次连接
        NotificationProbe.noteControllers(session.connectedControllers.size + 1)
        return super.onConnect(session, controller)
    }

    override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
        NotificationProbe.noteControllers(session.connectedControllers.size)
    }

    override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
        NotificationProbe.noteControllers((session.connectedControllers.size - 1).coerceAtLeast(0))
        synchronized(subscribers) {
            subscribers.values.forEach { it.remove(controller) }
        }
    }

    // ---------------------------------------------------------------- 浏览树

    override fun onGetLibraryRoot(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<MediaLibraryService.LibraryResult<MediaItem>> {
        // 车机「最近播放」入口（recent root hint）：直接把最近播放当根，
        // 否则车机首页的最近播放卡片会是空的。
        val root = if (params?.isRecent == true) {
            folderItem(RECENTS, "最近播放", library.recents.size)
        } else {
            MediaItem.Builder()
                .setMediaId(ROOT)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("YieYu Music")
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                        .build(),
                )
                .build()
        }
        return Futures.immediateFuture(
            MediaLibraryService.LibraryResult.ofItem(root, params),
        )
    }

    override fun onGetChildren(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<MediaLibraryService.LibraryResult<ImmutableList<MediaItem>>> {
        val children = childrenOf(parentId)
            ?: return Futures.immediateFuture(
                MediaLibraryService.LibraryResult.ofError(
                    MediaLibraryService.LibraryResult.RESULT_ERROR_BAD_VALUE,
                ),
            )
        return Futures.immediateFuture(
            MediaLibraryService.LibraryResult.ofItemList(pageOf(children, page, pageSize), params),
        )
    }

    override fun onGetItem(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String,
    ): ListenableFuture<MediaLibraryService.LibraryResult<MediaItem>> {
        val item = itemOf(mediaId)
            ?: return Futures.immediateFuture(
                MediaLibraryService.LibraryResult.ofError(
                    MediaLibraryService.LibraryResult.RESULT_ERROR_BAD_VALUE,
                ),
            )
        return Futures.immediateFuture(
            MediaLibraryService.LibraryResult.ofItem(item, null),
        )
    }

    override fun onSubscribe(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<MediaLibraryService.LibraryResult<Void>> {
        synchronized(subscribers) {
            subscribers.getOrPut(parentId) { mutableMapOf() }[browser] = fingerprintOf(parentId)
        }
        return Futures.immediateFuture(MediaLibraryService.LibraryResult.ofVoid())
    }

    override fun onUnsubscribe(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
    ): ListenableFuture<MediaLibraryService.LibraryResult<Void>> {
        synchronized(subscribers) {
            subscribers[parentId]?.remove(browser)
        }
        return Futures.immediateFuture(MediaLibraryService.LibraryResult.ofVoid())
    }

    /**
     * 资料库变了（收藏/歌单/最近播放增删，或冷启动读盘刚补上）：
     * 只通知真正变了的已订阅节点。recordPlayed 每次切歌都会动 snapshot，
     * 不做指纹过滤的话车机浏览页会被通知刷个不停。
     * 由 PlaybackService 收集 library.snapshot 后调用（主线程）。
     */
    fun onLibraryChanged(session: MediaLibraryService.MediaLibrarySession) {
        val pending = synchronized(subscribers) {
            subscribers.flatMap { (parentId, browsers) ->
                val fingerprint = fingerprintOf(parentId)
                browsers.entries
                    .filter { it.value != fingerprint }
                    .map { (browser, _) ->
                        browsers[browser] = fingerprint
                        Triple(browser, parentId, childrenOf(parentId)?.size ?: 0)
                    }
            }
        }
        pending.forEach { (browser, parentId, count) ->
            runCatching { session.notifyChildrenChanged(browser, parentId, count, null) }
        }
    }

    // ---------------------------------------------------------------- 搜索

    override fun onSearch(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<MediaLibraryService.LibraryResult<Void>> {
        val future = SettableFuture.create<MediaLibraryService.LibraryResult<Void>>()
        scope.launch {
            val results = search(query)
            // 协议要求：先 notify 结果条数，浏览器再来 onGetSearchResult 取明细
            runCatching {
                session.notifySearchResultChanged(browser, query, results.size, params)
            }
            future.set(MediaLibraryService.LibraryResult.ofVoid())
        }
        return future
    }

    override fun onGetSearchResult(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<MediaLibraryService.LibraryResult<ImmutableList<MediaItem>>> {
        val cached = searchCache?.takeIf { it.first == query }?.second
        if (cached != null) {
            return Futures.immediateFuture(
                MediaLibraryService.LibraryResult.ofItemList(
                    pageOf(searchItems(query, cached), page, pageSize),
                    params,
                ),
            )
        }
        // 没走 onSearch 直接取结果（或进程重启丢了缓存）：现搜一次再回
        val future =
            SettableFuture.create<MediaLibraryService.LibraryResult<ImmutableList<MediaItem>>>()
        scope.launch {
            val results = search(query)
            future.set(
                MediaLibraryService.LibraryResult.ofItemList(
                    pageOf(searchItems(query, results), page, pageSize),
                    params,
                ),
            )
        }
        return future
    }

    /**
     * 真搜索：平台传 null = 全局设置当前平台（与搜索页默认一致）。
     * 失败回空列表而不是抛错：车机上显示「无结果」比弹错误码可读，
     * 且搜索失败不该影响正在播放的队列。
     */
    private suspend fun search(query: String): List<Song> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            searchCache = query to emptyList()
            return emptyList()
        }
        val results = try {
            musicRepository.search(trimmed, page = 1, pageSize = SEARCH_PAGE_SIZE, platform = null)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        searchCache = query to results
        return results
    }

    private fun searchItems(query: String, songs: List<Song>): List<MediaItem> =
        songs.mapIndexed { index, song -> songItem(song, "search:${Uri.encode(query)}", index) }

    // ---------------------------------------------------------------- 点播拦截

    override fun onAddMediaItems(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
    ): ListenableFuture<MutableList<MediaItem>> {
        val first = mediaItems.firstOrNull()
            ?: return Futures.immediateFuture(mediaItems)
        // 语音「播放某某」：条目没有 mediaId，只有 searchQuery
        val searchQuery = first.requestMetadata.searchQuery
        if (!searchQuery.isNullOrBlank()) {
            val future = SettableFuture.create<MutableList<MediaItem>>()
            scope.launch {
                val results = search(searchQuery)
                if (results.isEmpty()) {
                    future.set(mutableListOf())
                } else {
                    player.setQueue(results, 0)
                    future.set(queueItems(results).toMutableList())
                }
            }
            return future
        }
        val resolved = resolvePlayable(first)
            ?: return Futures.immediateFuture(mediaItems)
        player.setQueue(resolved.songs, resolved.startIndex)
        return Futures.immediateFuture(queueItems(resolved.songs).toMutableList())
    }

    override fun onSetMediaItems(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val target = mediaItems.getOrNull(startIndex.coerceIn(0, (mediaItems.size - 1).coerceAtLeast(0)))
            ?: return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs),
            )
        val searchQuery = target.requestMetadata.searchQuery
        if (!searchQuery.isNullOrBlank()) {
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            scope.launch {
                val results = search(searchQuery)
                if (results.isEmpty()) {
                    future.set(
                        MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L),
                    )
                } else {
                    player.setQueue(results, 0)
                    future.set(
                        MediaSession.MediaItemsWithStartPosition(queueItems(results), 0, 0L),
                    )
                }
            }
            return future
        }
        val resolved = resolvePlayable(target)
            ?: return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs),
            )
        player.setQueue(resolved.songs, resolved.startIndex)
        // startPositionMs 不透传：浏览点播语义是从头播这一首，
        // 引擎 setQueue 同样从 0 起，两边一致才不会出现位置跳变。
        return Futures.immediateFuture(
            MediaSession.MediaItemsWithStartPosition(
                queueItems(resolved.songs),
                resolved.startIndex,
                0L,
            ),
        )
    }

    private data class ResolvedQueue(val songs: List<Song>, val startIndex: Int)

    /**
     * 把一个浏览条目还原成「整队 + 起始下标」。
     * 认不出的条目（外部控制器塞的直链等）返回 null，调用方原样放行，
     * 不劫持不属于浏览树的播放请求。
     */
    private fun resolvePlayable(item: MediaItem): ResolvedQueue? {
        val mediaId = item.mediaId
        // 文件夹被要求播放（语音「播放我的收藏」等）：整夹成队，从头播
        folderSongs(mediaId)?.let { songs ->
            if (songs.isNotEmpty()) return ResolvedQueue(songs, 0)
            return null
        }
        val parts = mediaId.split("|")
        if (parts.size != 5 || parts[0] != "song") return null
        val context = parts[1]
        val index = parts[2].toIntOrNull() ?: return null
        val platform = MusicPlatform.entries.firstOrNull { it.name == parts[3] } ?: return null
        val songId = Uri.decode(parts[4])
        val songs = contextSongs(context)
        if (songs.isNotEmpty()) {
            val atIndex = songs.getOrNull(index)
            if (atIndex != null && atIndex.id == songId && atIndex.source == platform) {
                return ResolvedQueue(songs, index)
            }
            // 列表在浏览后变过：按平台+id 重新定位，别按旧下标播错歌
            val relocated = songs.indexOfFirst { it.id == songId && it.source == platform }
            if (relocated >= 0) return ResolvedQueue(songs, relocated)
        }
        // 上下文已失效（搜索缓存丢了/歌被删了）：用条目自带 metadata 拼一首兜底，
        // 至少点了能响，而不是无反应。
        val metadata = item.mediaMetadata
        val fallback = Song(
            id = songId,
            title = metadata.title?.toString().orEmpty(),
            artist = metadata.artist?.toString().orEmpty(),
            album = metadata.albumTitle?.toString(),
            coverUrl = metadata.artworkUri?.toString(),
            durationMs = metadata.durationMs ?: 0L,
            source = platform,
        )
        return ResolvedQueue(listOf(fallback), 0)
    }

    // ---------------------------------------------------------------- 树数据

    private fun childrenOf(parentId: String): List<MediaItem>? = when {
        parentId == ROOT -> listOf(
            folderItem(FAVORITES, "收藏", library.favorites.size),
            folderItem(PLAYLISTS, "我的歌单", library.playlists.size),
            folderItem(RECENTS, "最近播放", library.recents.size),
        )
        parentId == PLAYLISTS -> library.playlists.map { playlist ->
            folderItem(
                mediaId = "playlist|${Uri.encode(playlist.id)}",
                title = playlist.name,
                count = playlist.songs.size,
                coverUrl = playlist.coverUrl,
                mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
            )
        }
        parentId == FAVORITES ->
            library.favorites.mapIndexed { index, song -> songItem(song, "fav", index) }
        parentId == RECENTS ->
            library.recents.mapIndexed { index, record -> songItem(record.song, "rec", index) }
        parentId.startsWith("playlist|") -> {
            val playlist = library.playlist(Uri.decode(parentId.removePrefix("playlist|")))
                ?: return null
            playlist.songs.mapIndexed { index, song ->
                songItem(song, "pl:${Uri.encode(playlist.id)}", index)
            }
        }
        else -> null
    }

    private fun itemOf(mediaId: String): MediaItem? = when {
        mediaId == ROOT -> folderItem(ROOT, "YieYu Music", 0)
        mediaId == FAVORITES -> folderItem(FAVORITES, "收藏", library.favorites.size)
        mediaId == PLAYLISTS -> folderItem(PLAYLISTS, "我的歌单", library.playlists.size)
        mediaId == RECENTS -> folderItem(RECENTS, "最近播放", library.recents.size)
        mediaId.startsWith("playlist|") -> {
            val playlist = library.playlist(Uri.decode(mediaId.removePrefix("playlist|")))
                ?: return null
            folderItem(
                mediaId = mediaId,
                title = playlist.name,
                count = playlist.songs.size,
                coverUrl = playlist.coverUrl,
                mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
            )
        }
        mediaId.startsWith("song|") -> {
            val parts = mediaId.split("|")
            if (parts.size != 5) return null
            val index = parts[2].toIntOrNull() ?: return null
            val platform = MusicPlatform.entries.firstOrNull { it.name == parts[3] }
                ?: return null
            val songId = Uri.decode(parts[4])
            val songs = contextSongs(parts[1])
            val song = songs.getOrNull(index)
                ?.takeIf { it.id == songId && it.source == platform }
                ?: songs.firstOrNull { it.id == songId && it.source == platform }
                ?: return null
            songItem(song, parts[1], songs.indexOf(song))
        }
        else -> null
    }

    /** 文件夹 id -> 其歌曲列表（点播文件夹用）；非文件夹返回 null */
    private fun folderSongs(mediaId: String): List<Song>? = when {
        mediaId == FAVORITES -> library.favorites
        mediaId == RECENTS -> library.recents.map { it.song }
        mediaId == ROOT ->
            library.recents.map { it.song }.ifEmpty { library.favorites }
        mediaId.startsWith("playlist|") ->
            library.playlist(Uri.decode(mediaId.removePrefix("playlist|")))?.songs
        else -> null
    }

    private fun contextSongs(context: String): List<Song> = when {
        context == "fav" -> library.favorites
        context == "rec" -> library.recents.map { it.song }
        context.startsWith("pl:") ->
            library.playlist(Uri.decode(context.removePrefix("pl:")))?.songs.orEmpty()
        context.startsWith("search:") -> {
            val query = Uri.decode(context.removePrefix("search:"))
            searchCache?.takeIf { it.first == query }?.second.orEmpty()
        }
        else -> emptyList()
    }

    /** 节点内容指纹：只为判断「要不要通知浏览器刷新」，不求完备 */
    private fun fingerprintOf(parentId: String): String {
        val children = childrenOf(parentId) ?: return "missing"
        return children.joinToString(",") { it.mediaId }
    }

    private fun pageOf(
        items: List<MediaItem>,
        page: Int,
        pageSize: Int,
    ): ImmutableList<MediaItem> {
        if (pageSize <= 0) return ImmutableList.of()
        val from = page.toLong() * pageSize.toLong()
        if (from >= items.size) return ImmutableList.of()
        val to = minOf(items.size.toLong(), from + pageSize.toLong()).toInt()
        return ImmutableList.copyOf(items.subList(from.toInt(), to))
    }

    // ---------------------------------------------------------------- 条目构建

    private fun folderItem(
        mediaId: String,
        title: String,
        count: Int,
        coverUrl: String? = null,
        mediaType: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
    ): MediaItem = MediaItem.Builder()
        .setMediaId(mediaId)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setSubtitle(if (count > 0) "$count 首" else "暂无歌曲")
                .setArtworkUri(coverUrl?.takeIf { it.isNotBlank() }?.let(Uri::parse))
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(mediaType)
                .build(),
        )
        .build()

    /** 浏览条目：不带 URI，点播时由 onAdd/onSetMediaItems 拦截还原成队列 */
    private fun songItem(song: Song, context: String, index: Int): MediaItem =
        MediaItem.Builder()
            .setMediaId(
                "song|$context|$index|${song.source.name}|${Uri.encode(song.id)}",
            )
            .setMediaMetadata(songMetadata(song))
            .build()

    /**
     * 引擎格式条目：与 ExoMusicPlayer.toMediaItem 同格式
     * （mediaId 带队列下标、uri 走 yieyu:// 懒解析），
     * 保证会话塞给 Exo 的队列与引擎 state.queue 逐首对齐。
     */
    private fun queueItems(songs: List<Song>): List<MediaItem> =
        songs.mapIndexed { index, song ->
            MediaItem.Builder()
                .setMediaId("$index|${song.source.name}|${song.id}")
                .setUri(
                    // 与 ExoMusicPlayer 的 MEDIA_URI_PREFIX 同值（那边是 private，
                    // 这里复制字面量并注明出处；改协议时两处一起改）
                    Uri.parse(
                        "yieyu://song/" + song.source.name + "/" + Uri.encode(song.id),
                    ),
                )
                .setMediaMetadata(songMetadata(song))
                .build()
        }

    private fun songMetadata(song: Song): MediaMetadata = MediaMetadata.Builder()
        .setTitle(song.title)
        .setArtist(song.artist)
        .setAlbumTitle(song.album)
        .setSubtitle(song.artist)
        .setArtworkUri(song.coverUrl?.takeIf { it.isNotBlank() }?.let(Uri::parse))
        .setDurationMs(song.durationMs.takeIf { it > 0L })
        .setIsBrowsable(false)
        .setIsPlayable(true)
        .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        .build()

    companion object {
        const val ROOT = "root"
        const val FAVORITES = "favorites"
        const val PLAYLISTS = "playlists"
        const val RECENTS = "recents"
        private const val SEARCH_PAGE_SIZE = 30
    }
}

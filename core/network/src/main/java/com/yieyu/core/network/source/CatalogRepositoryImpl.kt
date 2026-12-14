package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AlbumDetail
import com.yieyu.core.domain.model.AlbumSummary
import com.yieyu.core.domain.model.ArtistDetail
import com.yieyu.core.domain.model.ArtistWikiSection
import com.yieyu.core.domain.util.SimilarArtists
import com.yieyu.core.domain.model.ChartSummary
import com.yieyu.core.domain.model.OnlinePlaylist
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPage
import com.yieyu.core.domain.repository.CatalogRepository
import com.yieyu.core.domain.repository.MusicPlatform
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.withLock

/**
 * 在线目录的数据层实现。
 *
 * 为什么不套 `MusicApiService` + 实体模型那一层：那层存在的原因是「解析直链」要走
 * 另一台服务、有成败语义要翻译。目录这几个接口是**纯客户端只读接口**，
 * 多一层 DTO 只是多一处能写错的地方，这里直接 [NeteaseApi] → 领域模型。
 *
 * [playlistSongs] 的 trackIds 单独缓存：一个 200 首歌单要翻 4 页，
 * 不缓存就会每翻一页都重新拉一次歌单头（白花三次请求）。
 */
@Singleton
class CatalogRepositoryImpl @Inject constructor(
    private val netease: NeteaseApi,
    kuwo: KuwoSearchProvider,
    kugou: KugouSearchProvider,
    qq: QqSearchProvider,
    bilibili: BilibiliSearchProvider,
    qishui: QishuiSearchProvider,
    neteaseProvider: NeteaseSearchProvider,
) : CatalogRepository {

    /** 非网易云没有专辑/歌手目录接口，详情页靠各平台搜索降级凑（见 album/artist） */
    private val providers: Map<MusicPlatform, PlatformSearchProvider> =
        listOf(neteaseProvider, kuwo, kugou, qq, bilibili, qishui).associateBy { it.platform }

    private val cacheLock = Any()
    private val playlistCache = HashMap<String, CachedPlaylist>()

    override suspend fun personalizedPlaylists(limit: Int): List<OnlinePlaylist> =
        netease.personalizedPlaylists(limit.coerceIn(1, 100)).map { it.toDomain() }

    override suspend fun toplists(): List<ChartSummary> = netease.toplists().map {
        ChartSummary(
            id = it.id,
            name = it.name,
            coverUrl = it.cover,
            updateFrequency = it.updateFrequency,
        )
    }

    override suspend fun playlist(id: String): OnlinePlaylist? = detailCached(id)?.toDomain()

    override suspend fun playlistSongs(id: String, offset: Int, limit: Int): SongPage {
        val detail = detailCached(id) ?: return SongPage()
        val ids = detail.trackIds
        if (ids.isEmpty()) return SongPage()

        // offset 为负时 drop() 直接抛异常；limit 也要封顶，别一次拉几千首详情
        val from = offset.coerceAtLeast(0)
        val slice = ids.drop(from).take(limit.coerceIn(1, 200))
        if (slice.isEmpty()) return SongPage()

        // 详情接口不保证返回顺序，也不保证全都回来（下架的歌会静默消失），
        // 所以按 trackIds 的顺序重新排一遍：顺序错了比少几首更让人难受。
        val byId = netease.songsByIds(slice).associateBy { it.id }
        val songs = slice.mapNotNull { byId[it]?.toDomain() }
        return SongPage(
            songs = songs,
            hasMore = from + slice.size < ids.size,
        )
    }

    override suspend fun album(
        platform: MusicPlatform,
        id: String?,
        name: String?,
    ): AlbumDetail? {
        val albumId = id?.trim()?.takeIf { it.isNotBlank() && it != "-" }
        val albumName = name?.trim()?.takeIf { it.isNotBlank() }
        if (platform == MusicPlatform.NETEASE && albumId != null) {
            val album = netease.albumDetail(albumId)
            if (album != null) {
                return AlbumDetail(
                    id = album.id,
                    name = album.name,
                    coverUrl = album.cover,
                    artist = album.artist,
                    artistId = album.artistId,
                    publishYear = album.publishYear,
                    songs = album.songs.map { it.toDomain() },
                    source = platform,
                )
            }
            // 目录接口偶发验证墙/下架：有专辑名就降级按名搜，不让入口点了没反应
            if (albumName == null) return null
        }
        // 非网易云（或网易云只有名字）：用该平台搜索按专辑名凑曲目，
        // 有 albumId 时按 id 精确过滤，没有就按专辑名完全一致过滤
        val keyword = albumName ?: return null
        val songs = searchSongs(platform, keyword).filter { song ->
            when {
                albumId != null && song.albumId != null -> song.albumId == albumId
                else -> song.album.equals(keyword, ignoreCase = true)
            }
        }
        if (songs.isEmpty()) return null
        val first = songs.first()
        return AlbumDetail(
            id = albumId ?: first.albumId.orEmpty(),
            name = first.album ?: keyword,
            coverUrl = first.coverUrl,
            artist = first.artist.takeIf { it.isNotBlank() },
            artistId = first.artistId,
            songs = songs,
            source = platform,
        )
    }

    override suspend fun artist(
        platform: MusicPlatform,
        id: String?,
        name: String?,
    ): ArtistDetail? {
        val artistId = id?.trim()?.takeIf { it.isNotBlank() && it != "-" }
        val artistName = name?.trim()?.takeIf { it.isNotBlank() }
        if (platform == MusicPlatform.NETEASE && artistId != null) {
            val artist = netease.artistDetail(artistId)
            if (artist != null) {
                // 专辑单独一个接口；拉失败就当没有专辑，不要让整页挂掉
                val albums = try {
                    netease.artistAlbums(artistId)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
                val hotSongs = artist.hotSongs.map { it.toDomain() }
                // 百科分节单独一个接口；拉失败当没有，不让整页挂掉
                val wiki = netease.artistIntroduction(artistId).map {
                    ArtistWikiSection(title = it.title, text = it.text)
                }
                // 相似歌手：平台无公开匿名接口，按热门曲真实合作关系派生
                // （网易云曲目带歌手 id，点进相关歌手更准）
                val refsBySongId = artist.hotSongs.associate { song ->
                    song.id to song.artistRefs.map {
                        SimilarArtists.Ref(id = it.id, name = it.name)
                    }
                }
                return ArtistDetail(
                    id = artist.id,
                    name = artist.name,
                    avatarUrl = artist.avatar,
                    albumCount = artist.albumCount,
                    hotSongs = hotSongs,
                    albums = albums.map {
                        AlbumSummary(
                            id = it.id,
                            name = it.name,
                            coverUrl = it.cover,
                            publishYear = it.publishYear,
                            source = platform,
                        )
                    },
                    source = platform,
                    briefDesc = artist.briefDesc,
                    aliases = artist.aliases,
                    songCount = artist.songCount,
                    mvCount = artist.mvCount,
                    wikiSections = wiki,
                    similarArtists = SimilarArtists.derive(
                        selfId = artist.id,
                        selfName = artist.name,
                        songs = hotSongs,
                        source = platform,
                        refsOf = { song ->
                            refsBySongId[song.id]
                                ?: SimilarArtists.refsFromArtistString(song)
                        },
                    ),
                )
            }
            if (artistName == null) return null
        }
        val keyword = artistName ?: return null
        val songs = searchSongs(platform, keyword).filter { song ->
            when {
                artistId != null && song.artistId != null -> song.artistId == artistId
                // 歌手串可能是「甲/乙」合唱，任一名字完全一致就算这位歌手的歌
                else -> song.artist.split("/", "、", "&")
                    .any { it.trim().equals(keyword, ignoreCase = true) }
            }
        }
        if (songs.isEmpty()) return null
        // 专辑列表从热门曲里按专辑分组派生：没有目录接口时这是能拿到的上限
        val albums = songs
            .filter { !it.album.isNullOrBlank() }
            .groupBy { it.albumId ?: it.album.orEmpty() }
            .map { (key, group) ->
                AlbumSummary(
                    id = group.first().albumId.orEmpty(),
                    name = group.first().album.orEmpty(),
                    coverUrl = group.first().coverUrl,
                    source = platform,
                )
            }
        // 非网易云平台没有百科接口：briefDesc/wiki 保持空，UI 如实标注；
        // 相似歌手同样按合作关系派生（只有名字，点进靠名字降级搜）
        return ArtistDetail(
            id = artistId ?: songs.first().artistId.orEmpty(),
            name = keyword,
            avatarUrl = songs.first().coverUrl,
            albumCount = albums.size,
            hotSongs = songs,
            albums = albums,
            source = platform,
            similarArtists = SimilarArtists.derive(
                selfId = artistId,
                selfName = keyword,
                songs = songs,
                source = platform,
                refsOf = SimilarArtists::refsFromArtistString,
            ),
        )
    }

    /** 详情降级用的平台搜索：两页凑够曲目，失败如实抛给上层显示错误态 */
    private suspend fun searchSongs(platform: MusicPlatform, keyword: String): List<Song> {
        val provider = providers[platform] ?: return emptyList()
        val songs = mutableListOf<Song>()
        for (page in 1..2) {
            val result = provider.search(keyword, page, 50)
            songs += result.songs.map { it.toDomain(platform) }
            if (result.songs.size < 50) break
        }
        return songs.distinctBy { it.id }
    }

    private fun PlatformSong.toDomain(platform: MusicPlatform): Song = Song(
        id = id,
        title = name,
        artist = artist,
        album = album,
        albumId = albumId,
        artistId = artistId,
        coverUrl = cover,
        durationMs = durationMs,
        source = platform,
        platformAltId = altId,
        releaseYear = releaseYear,
    )

    // ------------------------------------------------------------ 内部

    // 同一歌单的并发请求只发一次（翻页+预加载同时进来时不重复打接口）
    private val fetchLocks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

    private suspend fun detailCached(id: String): NeteasePlaylistDetail? {
        fun fresh(): NeteasePlaylistDetail? = synchronized(cacheLock) {
            val cached = playlistCache[id] ?: return null
            if (System.currentTimeMillis() - cached.at < CACHE_TTL_MS) {
                cached.detail
            } else {
                playlistCache.remove(id)
                null
            }
        }
        fresh()?.let { return it }
        val lock = fetchLocks.getOrPut(id) { kotlinx.coroutines.sync.Mutex() }
        return lock.withLock {
            fresh()?.let { return@withLock it }
            val detail = netease.playlistDetail(id) ?: return@withLock null
            synchronized(cacheLock) {
                // 淘汰最旧的一条，而不是满了就整表清空（清空会让所有歌单同时回源）
                while (playlistCache.size >= MAX_CACHED_PLAYLISTS) {
                    val eldest = playlistCache.entries.minByOrNull { it.value.at }?.key ?: break
                    playlistCache.remove(eldest)
                }
                // 时间戳记在拉取完成时：记在开始时 TTL 会被网络耗时吃掉一截
                playlistCache[id] = CachedPlaylist(System.currentTimeMillis(), detail)
            }
            detail
        }
    }

    private fun NeteasePlaylistDetail.toDomain(): OnlinePlaylist = OnlinePlaylist(
        id = id,
        name = name,
        coverUrl = cover,
        description = description,
        trackCount = trackCount,
        playCount = playCount,
        creator = creator,
        source = MusicPlatform.NETEASE,
    )

    private fun NeteaseSong.toDomain(): Song = Song(
        id = id,
        title = name,
        artist = artist,
        album = album,
        albumId = albumId,
        artistId = artistId,
        coverUrl = cover,
        durationMs = durationMs,
        // 目录里的一切都来自网易云公开接口，平台是确定的
        source = MusicPlatform.NETEASE,
        releaseYear = releaseYear,
    )

    private data class CachedPlaylist(val at: Long, val detail: NeteasePlaylistDetail)

    private companion object {
        /** 5 分钟：歌单曲目变动不频繁，但也不能缓存到用户以为 App 坏了 */
        const val CACHE_TTL_MS = 5 * 60 * 1000L
        const val MAX_CACHED_PLAYLISTS = 16
    }
}

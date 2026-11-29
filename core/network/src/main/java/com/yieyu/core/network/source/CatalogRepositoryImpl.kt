package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AlbumDetail
import com.yieyu.core.domain.model.AlbumSummary
import com.yieyu.core.domain.model.ArtistDetail
import com.yieyu.core.domain.model.ChartSummary
import com.yieyu.core.domain.model.OnlinePlaylist
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPage
import com.yieyu.core.domain.repository.CatalogRepository
import com.yieyu.core.domain.repository.MusicPlatform
import javax.inject.Inject
import javax.inject.Singleton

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
) : CatalogRepository {

    private val cacheLock = Any()
    private val playlistCache = HashMap<String, CachedPlaylist>()

    override suspend fun personalizedPlaylists(limit: Int): List<OnlinePlaylist> =
        netease.personalizedPlaylists(limit).map { it.toDomain() }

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

        val slice = ids.drop(offset).take(limit.coerceAtLeast(1))
        if (slice.isEmpty()) return SongPage()

        // 详情接口不保证返回顺序，也不保证全都回来（下架的歌会静默消失），
        // 所以按 trackIds 的顺序重新排一遍：顺序错了比少几首更让人难受。
        val byId = netease.songsByIds(slice).associateBy { it.id }
        val songs = slice.mapNotNull { byId[it]?.toDomain() }
        return SongPage(
            songs = songs,
            hasMore = offset + slice.size < ids.size,
        )
    }

    override suspend fun album(id: String): AlbumDetail? {
        val album = netease.albumDetail(id) ?: return null
        return AlbumDetail(
            id = album.id,
            name = album.name,
            coverUrl = album.cover,
            artist = album.artist,
            publishYear = album.publishYear,
            songs = album.songs.map { it.toDomain() },
        )
    }

    override suspend fun artist(id: String): ArtistDetail? {
        val artist = netease.artistDetail(id) ?: return null
        // 专辑单独一个接口；拉失败就当没有专辑，不要让整页挂掉
        val albums = runCatching { netease.artistAlbums(id) }.getOrDefault(emptyList())
        return ArtistDetail(
            id = artist.id,
            name = artist.name,
            avatarUrl = artist.avatar,
            albumCount = artist.albumCount,
            hotSongs = artist.hotSongs.map { it.toDomain() },
            albums = albums.map {
                AlbumSummary(
                    id = it.id,
                    name = it.name,
                    coverUrl = it.cover,
                    publishYear = it.publishYear,
                )
            },
        )
    }

    // ------------------------------------------------------------ 内部

    private suspend fun detailCached(id: String): NeteasePlaylistDetail? {
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            playlistCache[id]?.let { cached ->
                if (now - cached.at < CACHE_TTL_MS) return cached.detail
                playlistCache.remove(id)
            }
        }
        // 网络请求放在锁外面：拿锁期间做 IO 会把所有翻页串行化
        val detail = netease.playlistDetail(id) ?: return null
        synchronized(cacheLock) {
            if (playlistCache.size > MAX_CACHED_PLAYLISTS) playlistCache.clear()
            playlistCache[id] = CachedPlaylist(now, detail)
        }
        return detail
    }

    private fun NeteasePlaylistDetail.toDomain(): OnlinePlaylist = OnlinePlaylist(
        id = id,
        name = name,
        coverUrl = cover,
        description = description,
        trackCount = trackCount,
        playCount = playCount,
        creator = creator,
    )

    private fun NeteaseSong.toDomain(): Song = Song(
        id = id,
        title = name,
        artist = artist,
        album = album,
        coverUrl = cover,
        durationMs = durationMs,
        // 目录里的一切都来自网易云公开接口，平台是确定的
        source = MusicPlatform.NETEASE,
    )

    private data class CachedPlaylist(val at: Long, val detail: NeteasePlaylistDetail)

    private companion object {
        /** 5 分钟：歌单曲目变动不频繁，但也不能缓存到用户以为 App 坏了 */
        const val CACHE_TTL_MS = 5 * 60 * 1000L
        const val MAX_CACHED_PLAYLISTS = 16
    }
}

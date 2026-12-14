package com.yieyu.core.network.source

import com.yieyu.core.domain.lyric.WordLyricFormat
import com.yieyu.core.domain.model.AlbumSummary
import com.yieyu.core.domain.model.ArtistSummary
import com.yieyu.core.domain.model.CatalogSearchPage
import com.yieyu.core.domain.model.OnlinePlaylist
import com.yieyu.core.domain.model.SearchKind
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import javax.inject.Inject
import javax.inject.Singleton

/** 网易云：迁到 [PlatformSearchProvider] 抽象下，底层仍是 [NeteaseApi]（目录页也用它） */
@Singleton
class NeteaseSearchProvider @Inject constructor(
    private val api: NeteaseApi,
) : PlatformSearchProvider {

    override val platform: MusicPlatform = MusicPlatform.NETEASE

    /** 网易云四类搜索同一公开接口（type=1/10/100/1000 实测匿名可得） */
    override val supportedSearchKinds: Set<SearchKind> = SearchKind.entries.toSet()

    override suspend fun searchAlbums(
        keyword: String,
        page: Int,
        pageSize: Int,
    ): CatalogSearchPage<AlbumSummary> = api.searchAlbums(keyword, page, pageSize)

    override suspend fun searchArtists(
        keyword: String,
        page: Int,
        pageSize: Int,
    ): CatalogSearchPage<ArtistSummary> = api.searchArtists(keyword, page, pageSize)

    override suspend fun searchPlaylists(
        keyword: String,
        page: Int,
        pageSize: Int,
    ): CatalogSearchPage<OnlinePlaylist> = api.searchPlaylists(keyword, page, pageSize)

    override suspend fun search(keyword: String, page: Int, pageSize: Int): PlatformSearchPage =
        api.search(keyword, page, pageSize).toPlatformPage()

    /** 网易云真歌词搜索（type=1006）；其余平台无此接口走关键词+取词校验 */
    override suspend fun searchByLyric(
        fragment: String,
        pageSize: Int,
    ): PlatformSearchPage = api.searchLyrics(fragment, pageSize).toPlatformPage()

    private fun NeteasePage.toPlatformPage(): PlatformSearchPage {
        val result = this
        return PlatformSearchPage(
            songs = result.songs.map { song ->
                PlatformSong(
                    id = song.id,
                    name = song.name,
                    artists = song.artists.ifEmpty {
                        song.artist.split("/").map { it.trim() }.filter { it.isNotEmpty() }
                    },
                    album = song.album,
                    albumId = song.albumId,
                    artistId = song.artistId,
                    cover = song.cover,
                    durationMs = song.durationMs,
                    releaseYear = song.releaseYear,
                    tags = song.tags,
                )
            },
            total = result.total,
        )
    }

    override suspend fun suggest(keyword: String): List<String> = api.suggest(keyword)

    override suspend fun hotKeywords(): List<String> = api.hotKeywords()

    override suspend fun lyric(song: Song): PlatformLyric? {
        val lyric = api.lyric(song.id)
        val result = PlatformLyric(
            lrc = lyric.lrc,
            translation = lyric.translation,
            word = lyric.yrc,
            wordFormat = WordLyricFormat.YRC,
            roma = lyric.roma,
        )
        return result.takeUnless { it.isEmpty }
    }
}

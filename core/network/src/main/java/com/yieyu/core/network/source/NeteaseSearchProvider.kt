package com.yieyu.core.network.source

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
            yrc = lyric.yrc,
            roma = lyric.roma,
        )
        return result.takeUnless { it.isEmpty }
    }
}

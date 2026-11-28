package com.yieyu.core.network.netease

import com.yieyu.core.network.MusicApiService
import com.yieyu.core.network.model.AlbumEntity
import com.yieyu.core.network.model.ArtistEntity
import com.yieyu.core.network.model.LyricResponseEntity
import com.yieyu.core.network.model.PlayUrlResponseEntity
import com.yieyu.core.network.model.SearchResponseEntity
import com.yieyu.core.network.model.SongEntity
import javax.inject.Inject
import javax.inject.Singleton

/** 网易云直连 -> 内部契约 */
@Singleton
class NeteaseDirectMusicApiService @Inject constructor(
    private val client: NeteaseWeapiClient,
) : MusicApiService {

    override suspend fun search(keyword: String, page: Int, pageSize: Int): SearchResponseEntity {
        val response = client.search(keyword, page, pageSize)
        return SearchResponseEntity(
            code = response.code ?: 200,
            songs = response.result?.songs.orEmpty().map { it.toEntity() },
            total = response.result?.songCount ?: 0,
        )
    }

    override suspend fun getPlayUrl(songId: String, quality: String): PlayUrlResponseEntity {
        val response = client.songUrl(songId, quality)
        val item = response.data?.firstOrNull()

        if (item?.url.isNullOrBlank()) {
            return PlayUrlResponseEntity(
                code = 404,
                message = "当前音质不可用（可能需要登录或无版权）",
                quality = quality,
            )
        }
        return PlayUrlResponseEntity(code = 0, url = item?.url, quality = quality, size = item?.size)
    }

    override suspend fun getLyric(songId: String): LyricResponseEntity {
        val raw = client.lyric(songId).lrc?.lyric
        return if (raw.isNullOrBlank()) {
            LyricResponseEntity(code = 404, message = "暂无歌词")
        } else {
            LyricResponseEntity(code = 0, raw = raw)
        }
    }

    private fun NeteaseSong.toEntity(): SongEntity = SongEntity(
        id = id.toString(),
        name = name,
        artists = ar.map { ArtistEntity(id = it.id?.toString(), name = it.name) },
        album = al?.let { AlbumEntity(id = it.id?.toString(), name = it.name, coverUrl = it.picUrl) },
        durationMs = dt,
    )
}

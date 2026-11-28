package com.yieyu.core.network.netease

import com.yieyu.core.network.MusicApiService
import com.yieyu.core.network.model.AlbumEntity
import com.yieyu.core.network.model.ArtistEntity
import com.yieyu.core.network.model.LyricResponseEntity
import com.yieyu.core.network.model.PlayUrlResponseEntity
import com.yieyu.core.network.model.SearchResponseEntity
import com.yieyu.core.network.model.SongEntity

/**
 * 把平台接口适配成工程内部的 MusicApiService 契约，
 * 这样 Repository / Domain / UI 一行都不用改。
 */
class NeteaseMusicApiService(
    private val api: NeteaseApiService,
) : MusicApiService {

    override suspend fun search(keyword: String, page: Int, pageSize: Int): SearchResponseEntity {
        val safePage = page.coerceAtLeast(1)
        val response = api.search(
            keyword = keyword,
            limit = pageSize,
            offset = (safePage - 1) * pageSize,
        )
        val result = response.result
        return SearchResponseEntity(
            code = response.code ?: 200,
            songs = result?.songs.orEmpty().map { it.toEntity() },
            total = result?.songCount ?: 0,
        )
    }

    override suspend fun getPlayUrl(songId: String, quality: String): PlayUrlResponseEntity {
        val response = api.songUrl(songId, quality.toBitrate())
        val item = response.data?.firstOrNull()

        if (item?.url.isNullOrBlank()) {
            return PlayUrlResponseEntity(
                code = 404,
                message = "该音质不可用（平台可能需要登录或版权受限）",
                quality = quality,
            )
        }
        return PlayUrlResponseEntity(
            code = 0,
            url = item?.url,
            quality = quality,
            size = item?.size,
        )
    }

    override suspend fun getLyric(songId: String): LyricResponseEntity {
        val raw = api.lyric(songId).lrc?.lyric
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

    private fun String.toBitrate(): Int = when (this) {
        "lossless" -> 999_000
        "higher", "high" -> 320_000
        else -> 128_000
    }
}

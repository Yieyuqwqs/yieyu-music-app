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

/**
 * 网易云 -> 内部契约。
 * 搜索后再并行补一次 song/detail（拿封面 picUrl 与准确时长），
 * 因为 search 接口不自带封面。
 */
@Singleton
class NeteaseDirectMusicApiService @Inject constructor(
    private val api: NeteaseApiService,
) : MusicApiService {

    override suspend fun search(keyword: String, page: Int, pageSize: Int): SearchResponseEntity {
        val safePage = page.coerceAtLeast(1)
        val response = api.search(
            keyword = keyword,
            limit = pageSize,
            offset = (safePage - 1) * pageSize,
        )

        val songs = response.result?.songs.orEmpty()
        if (songs.isEmpty()) {
            return SearchResponseEntity(code = response.code ?: 200, songs = emptyList())
        }

        val details = runCatching {
            api.songDetail(ids = "[" + songs.joinToString(",") { it.id.toString() } + "]")
        }.getOrNull()?.songs.orEmpty().associateBy { it.id }

        return SearchResponseEntity(
            code = response.code ?: 200,
            songs = songs.map { song -> song.toEntity(details[song.id]) },
            total = response.result?.songCount ?: songs.size,
        )
    }

    override suspend fun getPlayUrl(songId: String, quality: String): PlayUrlResponseEntity {
        val response = api.songUrl(ids = "[$songId]", bitrate = quality.toBitrate())
        val item = response.data?.firstOrNull()

        if (item?.url.isNullOrBlank()) {
            return PlayUrlResponseEntity(
                code = 404,
                message = "当前音质不可用（匿名通常只能拿到 128k，无损需要登录）",
                quality = quality,
            )
        }
        return PlayUrlResponseEntity(
            code = 0,
            url = item?.url?.replaceFirst("http://", "https://"),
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

    override suspend fun suggestions(keyword: String): List<String> {
        if (keyword.isBlank()) return emptyList()
        val result = runCatching { api.suggest(keyword).result }.getOrNull() ?: return emptyList()
        return (result.songs + result.artists + result.albums)
            .mapNotNull { it.name }
            .filter { it.isNotBlank() }
            .distinct()
            .take(8)
    }

    private fun NeteaseSearchSong.toEntity(detail: NeteaseSongDetail?): SongEntity {
        val artists = detail?.artists?.takeIf { it.isNotEmpty() } ?: artists
        return SongEntity(
            id = id.toString(),
            name = detail?.name ?: name,
            artists = artists.map { ArtistEntity(id = it.id?.toString(), name = it.name) },
            album = detail?.album?.let {
                AlbumEntity(id = it.id?.toString(), name = it.name, coverUrl = it.picUrl)
            } ?: album?.let { AlbumEntity(id = it.id?.toString(), name = it.name) },
            durationMs = detail?.duration?.takeIf { it > 0 } ?: duration,
        )
    }

    private fun String.toBitrate(): Int = when (this) {
        "losstless", "lossless" -> 999_000
        "hires", "jymaster" -> 1_999_000
        "exhigh", "higher" -> 320_000
        else -> 128_000
    }
}

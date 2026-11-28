package com.yieyu.core.network.remote

import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.network.MusicApiService
import com.yieyu.core.network.model.AlbumEntity
import com.yieyu.core.network.model.ArtistEntity
import com.yieyu.core.network.model.LyricResponseEntity
import com.yieyu.core.network.model.PlayUrlResponseEntity
import com.yieyu.core.network.model.SearchResponseEntity
import com.yieyu.core.network.model.SongEntity
import com.yieyu.core.network.BuildConfig
import javax.inject.Inject
import javax.inject.Singleton

/** 把自建 API 的返回适配成工程内部契约 */
@Singleton
class RemoteMusicApiService @Inject constructor(
    private val api: RemoteApiService,
    private val settings: MusicSourceSettings,
) : MusicApiService {

    override suspend fun search(keyword: String, page: Int, pageSize: Int): SearchResponseEntity {
        val response = api.search(
            keyword = keyword,
            page = page.coerceAtLeast(1),
            pageSize = pageSize,
            source = settings.platform().apiValue,
        )

        val songs = response.songs.ifEmpty {
            response.data?.songs.orEmpty().ifEmpty { response.data?.list.orEmpty() }
                .ifEmpty { response.result?.songs.orEmpty().ifEmpty { response.result?.list.orEmpty() } }
        }

        return SearchResponseEntity(
            code = if (response.code == 0 || response.code == 200) 0 else response.code,
            message = response.message,
            songs = songs.map { it.toEntity() },
            total = response.total.takeIf { it > 0 }
                ?: response.data?.total ?: songs.size,
        )
    }

    override suspend fun getPlayUrl(songId: String, quality: String): PlayUrlResponseEntity {
        val response = api.playUrl(
            songId = songId,
            quality = quality,
            source = settings.platform().apiValue,
        )

        val url = response.url ?: response.data?.url
        if (url.isNullOrBlank()) {
            return PlayUrlResponseEntity(
                code = 404,
                message = response.message ?: "接口未返回播放地址",
                quality = quality,
            )
        }
        return PlayUrlResponseEntity(
            code = 0,
            url = url,
            quality = response.quality ?: response.data?.quality ?: quality,
            size = response.size ?: response.data?.size,
            headers = defaultStreamHeaders() + response.headers + response.data?.headers.orEmpty(),
        )
    }

    override suspend fun getLyric(songId: String): LyricResponseEntity {
        val response = api.lyric(songId, settings.platform().apiValue)
        val raw = response.lrc ?: response.lyric
            ?: response.data?.lrc ?: response.data?.lyric
        return if (raw.isNullOrBlank()) {
            LyricResponseEntity(code = 404, message = response.message ?: "暂无歌词")
        } else {
            LyricResponseEntity(code = 0, raw = raw)
        }
    }

    override suspend fun suggestions(keyword: String): List<String> {
        if (keyword.isBlank()) return emptyList()
        val response = runCatching { api.suggest(keyword, settings.platform().apiValue) }.getOrNull()
            ?: return emptyList()
        return (response.suggestions.ifEmpty { response.data })
            .filter { it.isNotBlank() }
            .distinct()
            .take(8)
    }

    private fun defaultStreamHeaders(): Map<String, String> = buildMap {
        if (BuildConfig.STREAM_USER_AGENT.isNotBlank()) put("User-Agent", BuildConfig.STREAM_USER_AGENT)
        if (BuildConfig.STREAM_REFERER.isNotBlank()) put("Referer", BuildConfig.STREAM_REFERER)
    }

    private fun RemoteSong.toEntity(): SongEntity = SongEntity(
        id = (id ?: songId).orEmpty(),
        name = name ?: title,
        artists = when {
            artists.isNotEmpty() -> artists.map { ArtistEntity(name = it) }
            !artist.isNullOrBlank() -> listOf(ArtistEntity(name = artist))
            else -> emptyList()
        },
        album = run {
            val coverUrl = cover ?: pic
            if (album == null && coverUrl == null) {
                null
            } else {
                AlbumEntity(name = album, coverUrl = coverUrl)
            }
        },
        durationMs = if (durationMs > 0) durationMs else duration * 1000L,
    )
}

package com.yieyu.core.network.lxs

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicSourceSettings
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
 * 把 LX-Source 网关适配成工程内部的 [MusicApiService] 契约。
 *
 * 设计上刻意「薄」：协议细节都在 [LxSourceClient]，这里只做三件事
 * —— 选平台、把网关错误翻成实体里的 code/message、把字段映射成实体。
 */
@Singleton
class LxSourceMusicApiService @Inject constructor(
    private val gateway: LxSourceGateway,
    private val settings: MusicSourceSettings,
) : MusicApiService {

    override suspend fun search(
        keyword: String,
        page: Int,
        pageSize: Int,
    ): SearchResponseEntity = try {
        val (songs, total) = gateway.search(settings.platform(), keyword, page, pageSize)
        SearchResponseEntity(code = 0, songs = songs.map { it.toEntity() }, total = total)
    } catch (e: LxError) {
        SearchResponseEntity(code = e.code, message = e.message)
    } catch (e: Exception) {
        SearchResponseEntity(code = 502, message = e.message ?: "搜索失败")
    }

    override suspend fun getPlayUrl(songId: String, quality: String): PlayUrlResponseEntity {
        val requested = AudioQuality.entries.firstOrNull { it.apiValue == quality } ?: AudioQuality.HIGH
        return try {
            val result = gateway.playUrl(settings.platform(), songId, requested)
            PlayUrlResponseEntity(
                code = 0,
                url = result.url,
                // 网关会因回落策略把 flac 降成 320k，这里回报实际档位
                quality = result.quality.apiValue,
                size = null,
                expiresAt = result.expiresAtMs,
                headers = emptyMap(),
            )
        } catch (e: LxError) {
            PlayUrlResponseEntity(code = e.code, message = e.message, quality = quality)
        } catch (e: Exception) {
            PlayUrlResponseEntity(code = 502, message = e.message ?: "取流失败", quality = quality)
        }
    }

    override suspend fun getLyric(songId: String): LyricResponseEntity = try {
        val raw = gateway.lyric(settings.platform(), songId)
        if (raw.isNullOrBlank()) {
            LyricResponseEntity(code = 404, message = "暂无歌词")
        } else {
            LyricResponseEntity(code = 0, raw = raw)
        }
    } catch (e: LxError) {
        LyricResponseEntity(code = e.code, message = e.message)
    } catch (e: Exception) {
        LyricResponseEntity(code = 502, message = e.message ?: "歌词获取失败")
    }

    /** 网关没有联想接口：保持空列表，搜索页的联想 chips 就不会出现 */
    override suspend fun suggestions(keyword: String): List<String> = emptyList()

    private fun LxSong.toEntity(): SongEntity = SongEntity(
        id = id,
        name = name,
        artists = artist.split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { ArtistEntity(name = it) },
        album = album?.takeIf { it.isNotBlank() }?.let {
            AlbumEntity(name = it, coverUrl = cover)
        } ?: cover?.takeIf { it.isNotBlank() }?.let {
            AlbumEntity(name = null, coverUrl = it)
        },
        durationMs = durationMs,
    )
}

package com.yieyu.core.network.model

import kotlinx.serialization.Serializable

@Serializable
data class ArtistEntity(
    val id: String? = null,
    val name: String? = null,
)

@Serializable
data class AlbumEntity(
    val id: String? = null,
    val name: String? = null,
    val coverUrl: String? = null,
)

@Serializable
data class SongEntity(
    val id: String,
    val name: String? = null,
    val artists: List<ArtistEntity> = emptyList(),
    val album: AlbumEntity? = null,
    val durationMs: Long = 0L,
)

@Serializable
data class SearchResponseEntity(
    val code: Int = 0,
    val message: String? = null,
    val songs: List<SongEntity> = emptyList(),
    val total: Int = 0,
)

@Serializable
data class PlayUrlResponseEntity(
    val code: Int = 0,
    val message: String? = null,
    val url: String? = null,
    val quality: String? = null,
    val size: Long? = null,
    val expiresAt: Long? = null,
    val headers: Map<String, String> = emptyMap(),
    /** 解析服务回报了非空 ekey（这条直链可能加密）；只作提示，不再据此拒绝播放 */
    val encrypted: Boolean = false,
)

@Serializable
data class LyricResponseEntity(
    val code: Int = 0,
    val message: String? = null,
    val raw: String? = null,
    /** 翻译歌词（与 [raw] 同一套时间轴）；没有就为 null */
    val translationRaw: String? = null,
)

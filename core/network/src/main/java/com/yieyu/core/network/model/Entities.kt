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
    /** 附属接口的第二种 id，透传到 Song.platformAltId，别在实体层丢掉 */
    val altId: String? = null,
    /** 专辑发行年份，透传到 Song.releaseYear（此前在实体层被丢） */
    val releaseYear: Int? = null,
    /** 版权/付费标记，透传到 Song.tags */
    val tags: List<String> = emptyList(),
)

@Serializable
data class SearchResponseEntity(
    val code: Int = 0,
    val message: String? = null,
    val songs: List<SongEntity> = emptyList(),
    /** 绝对总数，0 = 平台没给（未知）；与 PlatformSearchPage 同口径 */
    val total: Int = 0,
    /** provider 明确声明的下一页有无；null = 上层按 total/满页推导 */
    val hasMore: Boolean? = null,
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
    val fallbackUrl: String? = null,
    val backupUrl: String? = null,
    /** 网关原样回报的协议字段，只在内存管道透传（不落盘/不进日志/不进序列化描述符） */
    @kotlinx.serialization.Transient
    val ekey: String? = null,
)

@Serializable
data class LyricResponseEntity(
    val code: Int = 0,
    val message: String? = null,
    val raw: String? = null,
    /** 翻译歌词（与 [raw] 同一套时间轴）；没有就为 null */
    val translationRaw: String? = null,

    /** 音译原文（网易云 romalrc） */
    val romaRaw: String? = null,
    /** 逐字歌词原始文本（网易 YRC / 酷狗 KRC 明文）；为 null 表示这首没有逐字。 */
    val wordRaw: String? = null,
    /** [wordRaw] 的格式名（WordLyricFormat），与原文同进同出 */
    val wordFormat: String? = null,
)

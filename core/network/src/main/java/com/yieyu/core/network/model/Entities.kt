package com.yieyu.core.network.model

import com.yieyu.core.domain.model.EncryptionInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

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
    /**
     * 加密信息（ekey 值）：@Transient 只内存透传，绝不进序列化/
     * 落盘——实体其余字段可序列化，这一份密钥材料不行。
     */
    @Transient
    val encryption: EncryptionInfo? = null,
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
    /**
     * 逐字歌词原始文本（网易云 yrc，混合了 JSON 元信息行与括号时间标签）。
     * 解析在 C 侧完成；为 null 表示这首没有逐字，UI 退回行级高亮。
     */
    val wordRaw: String? = null,
)

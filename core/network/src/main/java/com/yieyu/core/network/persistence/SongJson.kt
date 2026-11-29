package com.yieyu.core.network.persistence

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import kotlinx.serialization.Serializable

/**
 * 歌曲的 JSON 形态。
 *
 * 抽出来是为了**只有一份**：用户库（收藏/歌单）和下载任务都要存 Song，
 * 各写一份 DTO 就会出现"库里能存的字段，下载记录里丢了"，而且改模型要改两处。
 */
@Serializable
internal data class SongDto(
    val id: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val coverUrl: String? = null,
    val durationMs: Long = 0L,
    val source: String = "netease",
)

internal fun Song.toDto(): SongDto = SongDto(
    id = id,
    title = title,
    artist = artist,
    album = album,
    coverUrl = coverUrl,
    durationMs = durationMs,
    source = source.apiValue,
)

/** 脏数据（id 为空等）返回 null，由调用方过滤，而不是在这里抛异常 */
internal fun SongDto.toDomainOrNull(): Song? {
    if (id.isBlank()) return null
    return Song(
        id = id,
        title = title,
        artist = artist,
        album = album?.ifBlank { null },
        coverUrl = coverUrl?.ifBlank { null },
        durationMs = durationMs.coerceAtLeast(0L),
        source = platformOf(source),
    )
}

/** 认不出来的平台代号按网易云兜底：老数据的默认来源，也是最不容易出错的假设 */
internal fun platformOf(apiValue: String): MusicPlatform =
    MusicPlatform.entries.firstOrNull { it.apiValue == apiValue } ?: MusicPlatform.NETEASE

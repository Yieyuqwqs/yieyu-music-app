package com.yieyu.core.network.persistence

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import kotlinx.serialization.Serializable

/** 歌曲的 JSON 形态。抽出来是为了只有一份：用户库（收藏/歌单）和下载任务都要存 Song，
 * 各写一份 DTO 就会出现"库里能存的字段，下载记录里丢了"，而且改模型要改两处。 */
@Serializable
internal data class SongDto(
    // 字段都给默认值：一首歌的脏数据不能让整份用户库/下载列表解码失败全丢
    val id: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String? = null,
    // 老数据没有这两个字段：默认值 null，解码不失败，入口降级按名字搜
    val albumId: String? = null,
    val artistId: String? = null,
    val coverUrl: String? = null,
    val durationMs: Long = 0L,
    val source: String = MusicPlatform.NETEASE.apiValue,
    // 老数据没有：默认 null，评论层按平台降级（见 Song.platformAltId）
    val platformAltId: String? = null,
    // 老数据没有：默认 null，时光机如实归「年份未知」（见 Song.releaseYear）
    val releaseYear: Int? = null,
    // 老数据没有：默认空（见 Song.tags）
    val tags: List<String> = emptyList(),
)

internal fun Song.toDto(): SongDto = SongDto(
    id = id,
    title = title,
    artist = artist,
    album = album,
    albumId = albumId,
    artistId = artistId,
    coverUrl = coverUrl,
    durationMs = durationMs,
    source = source.apiValue,
    platformAltId = platformAltId,
    releaseYear = releaseYear,
    tags = tags,
)

/** 脏数据（id 为空等）返回 null，由调用方过滤，而不是在这里抛异常 */
internal fun SongDto.toDomainOrNull(): Song? =
    id.takeIf { it.isNotBlank() }?.let {
        Song(
            id = id.trim(),
            title = title.trim().ifBlank { "未命名" },
            artist = artist.trim(),
            album = album?.trim()?.ifBlank { null },
            albumId = albumId?.trim()?.takeIf { it.isNotBlank() && it != "0" },
            artistId = artistId?.trim()?.takeIf { it.isNotBlank() && it != "0" },
            coverUrl = coverUrl?.trim()?.ifBlank { null },
            durationMs = durationMs.coerceIn(0L, MAX_DURATION_MS),
            source = platformOf(source),
            platformAltId = platformAltId?.trim()
                ?.takeIf { it.isNotBlank() && it != "0" },
            releaseYear = releaseYear?.takeIf { it in 1900..2100 },
            tags = tags.map { it.trim() }
                .filter { it.isNotEmpty() }.distinct().take(4),
        )
    }

private const val MAX_DURATION_MS = 24L * 60 * 60 * 1000

/** 认不出来的平台代号按网易云兜底：老数据的默认来源，也是最不容易出错的假设 */
internal fun platformOf(apiValue: String): MusicPlatform =
    MusicPlatform.entries.firstOrNull { it.apiValue.equals(apiValue.trim(), ignoreCase = true) }
        ?: MusicPlatform.NETEASE

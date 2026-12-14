package com.yieyu.core.network.model

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform

/** [source] 必须由调用方传入「这次搜索用的平台」，否则歌曲会丢掉自己的平台基因 */
fun SongEntity.toDomain(source: MusicPlatform = MusicPlatform.NETEASE): Song = Song(
    id = id.trim(),
    title = name?.trim().orEmpty(),
    artist = artists.mapNotNull { it.name?.trim() }
        .filter { it.isNotBlank() }
        .joinToString("/"),
    album = album?.name?.trim()?.takeIf { it.isNotBlank() },
    albumId = album?.id?.trim()?.takeIf { it.isNotBlank() && it != "0" },
    artistId = artists.firstOrNull()?.id?.trim()?.takeIf { it.isNotBlank() && it != "0" },
    coverUrl = album?.coverUrl?.trim()?.takeIf { it.isNotBlank() }
        ?.let { com.yieyu.core.network.source.SourceProtocol.toHttps(it) },
    durationMs = durationMs.coerceAtLeast(0L),
    source = source,
    platformAltId = altId?.trim()?.takeIf { it.isNotBlank() && it != "0" },
    releaseYear = releaseYear,
    tags = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
)

fun PlayUrlResponseEntity.toDomain(quality: AudioQuality): PlayUrl {
    val link = url?.trim()?.takeIf { it.isNotBlank() } ?: throw IllegalStateException("播放地址为空")
    require(com.yieyu.core.network.source.SourceProtocol.isValidHttpUrl(link)) {
        "播放地址不是 http/https 直链"
    }
    return PlayUrl(
        url = link,
        // 实际音质以解析服务回报为准（entity.quality 是 apiValue 或音质词，
        // qualityOf 两种都认），以前这里直接用请求档位，降档拿到 128k 也显示 FLAC。
        quality = com.yieyu.core.network.source.SourceProtocol.qualityOf(this.quality, quality),
        sizeBytes = size?.takeIf { it > 0L },
        expiresAt = expiresAt?.takeIf { it > 0L },
        // 请求头里混进空白/CRLF 会让 OkHttp 在建请求时抛错，先在这里滤掉
        headers = headers.filterKeys { it.isNotBlank() && it.none { c -> c.isWhitespace() || c.isISOControl() } }
            .filterValues { v -> v.none { it == '\r' || it == '\n' } },
        encrypted = encrypted,
        encryption = encryption,
        fallbackUrl = fallbackUrl?.trim()?.takeIf { it.isNotBlank() },
        backupUrl = backupUrl?.trim()?.takeIf { it.isNotBlank() },
    )
}

fun LyricResponseEntity.toDomain(): Lyric {
    val raw = raw?.takeIf { it.isNotBlank() } ?: return Lyric.EMPTY
    val lines = raw.lineSequence()
        .mapNotNull { line ->
            val match = TIME_TAG.find(line) ?: return@mapNotNull null
            val text = line.substring(match.range.last + 1).trim()
            if (text.isEmpty()) return@mapNotNull null
            LyricLine(timeMs = match.toMillis(), text = text)
        }
        .sortedBy { it.timeMs }
        .toList()
    return Lyric(lines)
}

private val TIME_TAG = Regex("""\[(\d{1,2}):(\d{1,2})(?:[.:](\d{1,3}))?]""")

private fun MatchResult.toMillis(): Long {
    val minute = groupValues[1].toLongOrNull() ?: 0L
    val second = groupValues[2].toLongOrNull() ?: 0L
    val fraction = groupValues[3]
        .takeIf { it.isNotEmpty() }
        ?.padEnd(3, '0')
        ?.toLongOrNull()
        ?: 0L
    return minute * 60_000L + second * 1_000L + fraction
}

package com.yieyu.core.network.model

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform

/** [source] 必须由调用方传入「这次搜索用的平台」，否则歌曲会丢掉自己的平台基因 */
fun SongEntity.toDomain(source: MusicPlatform = MusicPlatform.NETEASE): Song = Song(
    id = id,
    title = name.orEmpty(),
    artist = artists.mapNotNull { it.name }
        .filter { it.isNotBlank() }
        .joinToString("/"),
    album = album?.name,
    coverUrl = album?.coverUrl,
    durationMs = durationMs,
    source = source,
)

fun PlayUrlResponseEntity.toDomain(quality: AudioQuality): PlayUrl {
    val link = url?.takeIf { it.isNotBlank() } ?: throw IllegalStateException("播放地址为空")
    return PlayUrl(
        url = link,
        quality = quality,
        sizeBytes = size,
        expiresAt = expiresAt,
        headers = headers,
        encrypted = encrypted,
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

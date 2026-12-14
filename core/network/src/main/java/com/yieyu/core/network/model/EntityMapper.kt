package com.yieyu.core.network.model

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.util.TextScan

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
        fallbackUrl = fallbackUrl?.trim()?.takeIf { it.isNotBlank() },
        backupUrl = backupUrl?.trim()?.takeIf { it.isNotBlank() },
        // ekey 原样透传：这里不 trim 不规范化（与 url 的清洗口径分开）
        ekey = ekey,
    )
}

fun LyricResponseEntity.toDomain(): Lyric {
    val raw = raw?.takeIf { it.isNotBlank() } ?: return Lyric.EMPTY
    val lines = raw.lineSequence()
        .mapNotNull { line ->
            val match = timeTagIn(line) ?: return@mapNotNull null
            line.substring(match.first).trim()
                .takeIf { it.isNotEmpty() }
                ?.let { LyricLine(timeMs = match.second, text = it) }
        }
        .sortedBy { it.timeMs }
        .toList()
    return Lyric(lines)
}

/**
 * 行内第一个 LRC 时间标签 [分:秒(.厘秒)]：返回 (标签后下标, 毫秒)。
 * 分/秒 1-2 位、厘秒 1-3 位，位数贪婪但超位整段不成立
 * （[123:45]、[1:234] 都不是标签），逐个 [ 试。
 */
private fun timeTagIn(line: String): Pair<Int, Long>? =
    TextScan.occurrences(line, "[").firstNotNullOfOrNull { timeTagAt(line, it) }

private fun timeTagAt(line: String, open: Int): Pair<Int, Long>? =
    (2 downTo 1).firstNotNullOfOrNull { minuteDigits ->
        val colon = open + 1 + minuteDigits
        val minuteOk = digitsSpan(line, open + 1, minuteDigits) &&
            colon < line.length && line[colon] == ':'
        (2 downTo 1).takeIf { minuteOk }?.firstNotNullOfOrNull { secondDigits ->
            val afterSecond = colon + 1 + secondDigits
            timeTagTail(line, open, colon, afterSecond)
                .takeIf { digitsSpan(line, colon + 1, secondDigits) }
        }
    }

private fun timeTagTail(
    line: String,
    open: Int,
    colon: Int,
    afterSecond: Int,
): Pair<Int, Long>? {
    val minute = line.substring(open + 1, colon).toLong()
    val second = line.substring(colon + 1, minOf(afterSecond, line.length))
        .toLongOrNull() ?: 0L
    val whole = (afterSecond + 1 to minute * 60_000L + second * 1_000L)
        .takeIf { afterSecond < line.length && line[afterSecond] == ']' }
    val fraction = (3 downTo 1).firstNotNullOfOrNull { fractionDigits ->
        val close = afterSecond + 1 + fractionDigits
        val valid = afterSecond < line.length && line[afterSecond] in ".:" &&
            digitsSpan(line, afterSecond + 1, fractionDigits) &&
            close < line.length && line[close] == ']'
        val fractionMs = line
            .substring(
                minOf(afterSecond + 1, line.length),
                minOf(close, line.length),
            )
            .padEnd(3, '0').toLongOrNull() ?: 0L
        (close + 1 to minute * 60_000L + second * 1_000L + fractionMs)
            .takeIf { valid }
    }
    return whole ?: fraction
}

private fun digitsSpan(text: String, start: Int, length: Int): Boolean =
    start + length <= text.length &&
        (start until start + length).all { TextScan.isDigit(text[it]) }

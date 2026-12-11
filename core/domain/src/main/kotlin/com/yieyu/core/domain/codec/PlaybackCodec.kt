package com.yieyu.core.domain.codec

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform

/**
 * 队列的纯文本编解码（不依赖 Android API，便于单测）。
 * 字段用 0x1F 分隔、记录用 0x1E 分隔，字段内的分隔符会被转义。
 *
 * 兼容性：老版本只写了 6 个字段（没有 [Song.source]）。解码时第 7 个字段缺失就按
 * [MusicPlatform.NETEASE] 兜底 —— 宁可让升级后的老队列"平台猜错"，也不能让用户的
 * 播放队列整体丢失。
 */
object PlaybackCodec {

    private const val FIELD = '\u001F'
    private const val RECORD = '\u001E'

    /** 老版本写入的字段数（id/标题/歌手/专辑/封面/时长） */
    private const val LEGACY_FIELDS = 6

    /** 当前版本写入的字段数（平台 + 专辑/歌手 id + 发行年份，老队列缺失时降级） */
    private const val FIELDS = 10

    fun encodeQueue(songs: List<Song>): String = songs.joinToString(RECORD.toString()) { song ->
        listOf(
            song.id,
            song.title,
            song.artist,
            song.album.orEmpty(),
            song.coverUrl.orEmpty(),
            song.durationMs.toString(),
            song.source.apiValue,
            song.albumId.orEmpty(),
            song.artistId.orEmpty(),
            song.releaseYear?.toString().orEmpty(),
        ).joinToString(FIELD.toString()) { escape(it) }
    }

    fun decodeQueue(raw: String?): List<Song> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(RECORD)
            .filter { it.isNotBlank() }
            .mapNotNull { record ->
                val parts = record.split(FIELD)
                if (parts.size < LEGACY_FIELDS) return@mapNotNull null
                val f = parts.map { unescape(it) }
                // id 空的记录取不到链、定位不了当前曲，留着只会让恢复
                // 停在一首播不了的歌上报错；丢弃它，其余队列照常恢复
                if (f[0].isBlank()) return@mapNotNull null
                Song(
                    id = f[0],
                    title = f[1],
                    artist = f[2],
                    album = f[3].ifBlank { null },
                    coverUrl = f[4].ifBlank { null },
                    durationMs = (f[5].toLongOrNull() ?: 0L).coerceAtLeast(0L),
                    source = if (f.size >= 7) platformOf(f[6]) else MusicPlatform.NETEASE,
                    albumId = f.getOrNull(7)?.ifBlank { null },
                    artistId = f.getOrNull(8)?.ifBlank { null },
                    releaseYear = f.getOrNull(9)?.toIntOrNull()
                        ?.takeIf { it in 1900..2100 },
                )
            }
    }

    /** 平台代号 → 枚举；认不出来的一律按网易云（老数据的默认来源） */
    private fun platformOf(apiValue: String): MusicPlatform =
        MusicPlatform.entries.firstOrNull { it.apiValue == apiValue } ?: MusicPlatform.NETEASE

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace(FIELD.toString(), "\\f")
        .replace(RECORD.toString(), "\\r")

    private fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                when (value[i + 1]) {
                    '\\' -> { out.append('\\'); i += 2 }
                    'f' -> { out.append(FIELD); i += 2 }
                    'r' -> { out.append(RECORD); i += 2 }
                    else -> { out.append(c); i++ }
                }
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }
}

package com.yieyu.core.domain.codec

import com.yieyu.core.domain.model.Song

/**
 * 队列的纯文本编解码（不依赖 Android API，便于单测）。
 * 字段用 0x1F 分隔、记录用 0x1E 分隔，字段内的分隔符会被转义。
 */
object PlaybackCodec {

    private const val FIELD = '\u001F'
    private const val RECORD = '\u001E'
    private const val FIELDS = 6

    fun encodeQueue(songs: List<Song>): String = songs.joinToString(RECORD.toString()) { song ->
        listOf(
            song.id,
            song.title,
            song.artist,
            song.album.orEmpty(),
            song.coverUrl.orEmpty(),
            song.durationMs.toString(),
        ).joinToString(FIELD.toString()) { escape(it) }
    }

    fun decodeQueue(raw: String?): List<Song> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(RECORD)
            .filter { it.isNotBlank() }
            .mapNotNull { record ->
                val parts = record.split(FIELD)
                if (parts.size < FIELDS) return@mapNotNull null
                val f = parts.map { unescape(it) }
                Song(
                    id = f[0],
                    title = f[1],
                    artist = f[2],
                    album = f[3].ifBlank { null },
                    coverUrl = f[4].ifBlank { null },
                    durationMs = f[5].toLongOrNull() ?: 0L,
                )
            }
    }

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

package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.Song
import java.text.Normalizer

/** 歌单内搜索：歌名/歌手/专辑直配 + 拼音全拼/首字母，不联网。 */
object SongSearchFilter {

    fun filter(songs: List<Song>, query: String): List<Song> =
        query.trim().takeIf { it.isNotEmpty() }
            ?.let { keyword -> songs.filter { matches(it, keyword) } }
            ?: songs

    fun matches(song: Song, query: String): Boolean {
        val keyword = query.trim().lowercase()
        val compact = keyword.filterNot { it.isWhitespace() }
        val fields = listOf(song.title, song.artist, song.album.orEmpty())
        return fields.any { field ->
            field.lowercase().contains(keyword) ||
                pinyinForms(field).any { it.contains(compact) }
        }
    }

    /** 全拼连写与首字母串两种形态，如演员 → yanyuan / yy。 */
    internal fun pinyinForms(text: String): List<String> {
        val syllables = text.mapNotNull { char ->
            PinyinAnnotator.pinyinOf(char)?.let(::stripTones)
                ?: char.lowercaseChar().takeIf { it in 'a'..'z' || it in '0'..'9' }
                    ?.toString()
        }
        return listOf(
            syllables.joinToString(""),
            syllables.joinToString("") { it.take(1) },
        )
    }

    private fun stripTones(syllable: String): String =
        Normalizer.normalize(syllable, Normalizer.Form.NFD)
            .filter { it in 'a'..'z' }
}

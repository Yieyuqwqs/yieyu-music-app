package com.yieyu.music

import com.yieyu.core.player.LocalSong


/** 歌手 · 专辑 · 时长，缺项不占位 */
internal fun localSongSubtitle(song: LocalSong): String = listOfNotNull(
    song.artist,
    song.album,
    song.durationMs.takeIf { it > 0 }?.let { durationMs ->
        val sec = durationMs / 1000
        "%d:%02d".format(sec / 60, sec % 60)
    },
).joinToString(" · ")

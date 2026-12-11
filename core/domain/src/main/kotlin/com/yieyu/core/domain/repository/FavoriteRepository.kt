package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.Song

/** 收藏（红心） */
interface FavoriteRepository {
    fun favorites(): List<Song>
    fun isFavorite(songId: String): Boolean

    /** 按「平台 + id」复合键判断：不同平台同 id 是两首歌，不能互相串收藏状态 */
    fun isFavorite(song: Song): Boolean = isFavorite(song.id)

    fun toggle(song: Song)
}

package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.Song

/** 收藏（红心） */
interface FavoriteRepository {
    fun favorites(): List<Song>
    fun isFavorite(songId: String): Boolean
    fun toggle(song: Song)
}

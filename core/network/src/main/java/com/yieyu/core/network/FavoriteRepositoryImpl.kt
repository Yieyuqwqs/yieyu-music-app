package com.yieyu.core.network

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.network.library.LibraryCodec
import com.yieyu.core.network.library.LibraryStore
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 收藏（红心）。
 *
 * 从 P0 起它不再是"自己拿 SharedPreferences 存一份"，而是 [LibraryStore] 的一个视图：
 * 收藏、最近播放、自建歌单共用同一份 JSON 和同一把写锁。以前分成两份存储的后果是
 * 「歌单里的歌和收藏里的歌会对不上」——现在只有一个真相。
 *
 * 接口签名保持不变，[com.yieyu.music.SettingsViewModel] 等调用点无需改动。
 */
@Singleton
class FavoriteRepositoryImpl @Inject constructor(
    private val store: LibraryStore,
) : FavoriteRepository {

    override fun favorites(): List<Song> = store.snapshot.value.favorites

    override fun isFavorite(songId: String): Boolean = favorites().any { it.id == songId }

    override fun isFavorite(song: Song): Boolean =
        favorites().any { LibraryCodec.keyOf(it) == LibraryCodec.keyOf(song) }

    override fun toggle(song: Song) {
        store.update { current ->
            current.copy(favorites = LibraryCodec.toggleFavorite(current.favorites, song))
        }
    }
}

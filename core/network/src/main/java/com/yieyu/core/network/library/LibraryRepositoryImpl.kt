package com.yieyu.core.network.library

import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.PlayRecord
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.LibraryRepository
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.StateFlow

/**
 * [LibraryRepository] 的实现：所有业务规则都委托给 [LibraryCodec] 的纯函数，
 * 自己只负责"取当前快照 → 算下一份 → 交给 [LibraryStore] 落盘"。
 *
 * 这样同一份规则既被 UI 用到，也被单测直测，不存在"测的和跑的不是同一段逻辑"。
 */
@Singleton
class LibraryRepositoryImpl @Inject constructor(
    private val store: LibraryStore,
) : LibraryRepository {

    override val snapshot: StateFlow<LibrarySnapshot> = store.snapshot

    override val favorites: List<Song> get() = store.snapshot.value.favorites

    override val recents: List<PlayRecord> get() = store.snapshot.value.recents

    override val playlists: List<UserPlaylist> get() = store.snapshot.value.playlists

    override fun isFavorite(songId: String): Boolean = favorites.any { it.id == songId }

    override fun toggleFavorite(song: Song) {
        store.update { current ->
            current.copy(favorites = LibraryCodec.toggleFavorite(current.favorites, song))
        }
    }

    override fun recordPlayed(song: Song, nowMs: Long) {
        store.update { current ->
            current.copy(recents = LibraryCodec.addRecent(current.recents, song, nowMs))
        }
    }

    override fun playlist(id: String): UserPlaylist? = playlists.firstOrNull { it.id == id }

    override fun createPlaylist(name: String, nowMs: Long): UserPlaylist? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        if (playlists.size >= LibrarySnapshot.MAX_PLAYLISTS) return null
        // id 只是本地主键，不上传不联网，UUID 足够且不会撞
        val playlist = LibraryCodec.newPlaylist(
            id = UUID.randomUUID().toString(),
            name = trimmed,
            nowMs = nowMs,
        )
        store.update { it.copy(playlists = it.playlists + playlist) }
        return playlist
    }

    override fun renamePlaylist(id: String, name: String, nowMs: Long) {
        store.update { current ->
            current.copy(playlists = LibraryCodec.renamePlaylist(current.playlists, id, name, nowMs))
        }
    }

    override fun deletePlaylist(id: String) {
        store.update { current ->
            current.copy(playlists = LibraryCodec.deletePlaylist(current.playlists, id))
        }
    }

    override fun addToPlaylist(playlistId: String, song: Song, nowMs: Long): Boolean {
        val current = playlists
        val updated = LibraryCodec.addToPlaylist(current, playlistId, song, nowMs) ?: return false
        store.update { it.copy(playlists = updated) }
        return true
    }

    override fun addAllToPlaylist(playlistId: String, songs: List<Song>, nowMs: Long): Int {
        val current = playlists
        val target = current.firstOrNull { it.id == playlistId } ?: return 0
        val before = target.songs.size
        val updated = LibraryCodec.addAllToPlaylist(current, playlistId, songs, nowMs) ?: return 0
        if (updated === current) return 0
        store.update { it.copy(playlists = updated) }
        val after = updated.firstOrNull { it.id == playlistId }?.songs?.size ?: before
        return (after - before).coerceAtLeast(0)
    }

    override fun removeFromPlaylist(playlistId: String, songId: String, nowMs: Long) {
        store.update { current ->
            current.copy(
                playlists = LibraryCodec.removeFromPlaylist(current.playlists, playlistId, songId, nowMs),
            )
        }
    }
}

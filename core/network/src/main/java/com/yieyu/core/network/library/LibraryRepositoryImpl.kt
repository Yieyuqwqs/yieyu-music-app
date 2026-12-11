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

    override fun isFavorite(song: Song): Boolean =
        favorites.any { LibraryCodec.keyOf(it) == LibraryCodec.keyOf(song) }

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

    override fun removeRecent(song: Song) {
        store.update { current ->
            current.copy(recents = LibraryCodec.removeRecent(current.recents, song))
        }
    }

    override fun clearRecents() {
        store.update { current ->
            current.copy(recents = LibraryCodec.clearRecents())
        }
    }

    override fun playlist(id: String): UserPlaylist? = playlists.firstOrNull { it.id == id }

    override fun createPlaylist(name: String, nowMs: Long): UserPlaylist? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        // 上限检查和插入必须在同一次 update 里：先读快照再写，并发时能超上限/丢更新
        var created: UserPlaylist? = null
        store.update { current ->
            if (current.playlists.size >= LibrarySnapshot.MAX_PLAYLISTS) {
                current
            } else {
                val playlist = LibraryCodec.newPlaylist(
                    id = UUID.randomUUID().toString(),
                    name = trimmed,
                    nowMs = nowMs,
                )
                created = playlist
                current.copy(playlists = current.playlists + playlist)
            }
        }
        return created
    }

    override fun renamePlaylist(id: String, name: String, nowMs: Long) {
        store.update { current ->
            current.copy(playlists = LibraryCodec.renamePlaylist(current.playlists, id, name, nowMs))
        }
    }

    override fun setPlaylistCover(id: String, coverPath: String?, nowMs: Long) {
        store.update { current ->
            current.copy(
                playlists = LibraryCodec.setPlaylistCover(
                    current.playlists, id, coverPath, nowMs,
                ),
            )
        }
    }

    override fun deletePlaylist(id: String) {
        store.update { current ->
            current.copy(playlists = LibraryCodec.deletePlaylist(current.playlists, id))
        }
    }

    override fun addToPlaylist(playlistId: String, song: Song, nowMs: Long): Boolean {
        // 在 update 内部基于最新快照计算：先读后写会把并发的另一次修改整份盖掉
        var added = false
        store.update { current ->
            val updated = LibraryCodec.addToPlaylist(current.playlists, playlistId, song, nowMs)
            if (updated == null) {
                current
            } else {
                added = true
                current.copy(playlists = updated)
            }
        }
        return added
    }

    override fun addAllToPlaylist(playlistId: String, songs: List<Song>, nowMs: Long): Int {
        var addedCount = 0
        store.update { current ->
            val before = current.playlists.firstOrNull { it.id == playlistId }?.songs?.size
                ?: return@update current
            val updated = LibraryCodec.addAllToPlaylist(current.playlists, playlistId, songs, nowMs)
                ?: return@update current
            val after = updated.firstOrNull { it.id == playlistId }?.songs?.size ?: before
            // 以截断后的实际条数差为准：歌单满时多出来的歌没进去，不能虚报
            addedCount = (after - before).coerceAtLeast(0)
            current.copy(playlists = updated)
        }
        return addedCount
    }

    override fun removeFromPlaylist(playlistId: String, songId: String, nowMs: Long) {
        store.update { current ->
            current.copy(
                playlists = LibraryCodec.removeFromPlaylist(current.playlists, playlistId, songId, nowMs),
            )
        }
    }

    override fun replaceSnapshot(snapshot: LibrarySnapshot) {
        // LibraryStore.update 内部会 sanitize，这里直接交整份
        store.update { snapshot }
    }

    override fun removeFromPlaylist(playlistId: String, song: Song, nowMs: Long) {
        store.update { current ->
            current.copy(
                playlists = LibraryCodec.removeFromPlaylist(
                    current.playlists,
                    playlistId,
                    song.id,
                    song.source,
                    nowMs,
                ),
            )
        }
    }
}

package com.yieyu.core.network.library

import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.PlayRecord
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.MusicPlatform
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 用户库的 JSON 编解码 + 所有增删改的**纯函数**。
 *
 * 为什么把逻辑单独放一个对象里：这些规则（去重、置顶、截断、清洗脏数据）是最容易出错、
 * 也最值得写单测的部分，而它们完全不需要 Android。放在这里就能在纯 JVM 上测，
 * 不用起模拟器。
 *
 * 兼容性：JSON 里带 [VERSION]，以后字段变了靠它做迁移。解析失败**绝不抛异常**——
 * 本地文件坏了最多是库空了（用户会重新收藏），但绝不能让 App 起不来。
 */
internal object LibraryCodec {

    /** 当前存储格式版本。加字段不升版本；改语义/删字段才升。 */
    const val VERSION = 1

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun encode(snapshot: LibrarySnapshot): String = json.encodeToString(
        LibraryDto(
            version = VERSION,
            favorites = snapshot.favorites.map { it.toDto() },
            recents = snapshot.recents.map { PlayDto(it.song.toDto(), it.playedAt) },
            playlists = snapshot.playlists.map { p ->
                PlaylistDto(
                    id = p.id,
                    name = p.name,
                    createdAt = p.createdAt,
                    updatedAt = p.updatedAt,
                    songs = p.songs.map { it.toDto() },
                )
            },
        ),
    )

    fun decode(raw: String?): LibrarySnapshot {
        if (raw.isNullOrBlank()) return LibrarySnapshot()
        val dto = runCatching { json.decodeFromString<LibraryDto>(raw) }.getOrNull()
            ?: return LibrarySnapshot()
        return sanitize(
            LibrarySnapshot(
                favorites = dto.favorites.mapNotNull { it.toDomainOrNull() },
                recents = dto.recents.mapNotNull { p ->
                    p.song.toDomainOrNull()?.let { PlayRecord(it, p.playedAt) }
                },
                playlists = dto.playlists.mapNotNull { p ->
                    val name = p.name.trim()
                    if (p.id.isBlank() || name.isEmpty()) return@mapNotNull null
                    UserPlaylist(
                        id = p.id,
                        name = name,
                        createdAt = p.createdAt,
                        updatedAt = p.updatedAt,
                        songs = p.songs.mapNotNull { it.toDomainOrNull() },
                    )
                },
            ),
        )
    }

    /**
     * 清洗：去重 + 截断。所有写入和读取都过一遍，保证内存里的快照永远是合法形状。
     * 这样 UI 层不用到处写防御性代码。
     */
    fun sanitize(snapshot: LibrarySnapshot): LibrarySnapshot = LibrarySnapshot(
        favorites = snapshot.favorites
            .filter { it.id.isNotBlank() }
            .distinctBy { it.id }
            .take(LibrarySnapshot.MAX_FAVORITES),
        recents = snapshot.recents
            .filter { it.song.id.isNotBlank() }
            // 先按时间倒序再按歌去重：顺序不能只靠写入端保证，
            // 磁盘上的历史数据可能被降级、手改或旧版本写成别的顺序。
            .sortedByDescending { it.playedAt }
            .distinctBy { it.song.id }
            .take(LibrarySnapshot.MAX_RECENTS),
        playlists = snapshot.playlists
            .filter { it.id.isNotBlank() && it.name.isNotBlank() }
            .distinctBy { it.id }
            .take(LibrarySnapshot.MAX_PLAYLISTS)
            .map { p -> p.copy(songs = p.songs.distinctBy { it.id }.take(LibrarySnapshot.MAX_PLAYLIST_SONGS)) },
    )

    /** 收藏开关：已收藏则移除，未收藏则置顶（用户刚点的歌应该一眼看到） */
    fun toggleFavorite(current: List<Song>, song: Song): List<Song> {
        if (song.id.isBlank()) return current
        val rest = current.filterNot { it.id == song.id }
        return if (rest.size == current.size) listOf(song) + rest else rest
    }

    /** 最近播放：同曲只留一条、时间刷新、置顶、截断 */
    fun addRecent(
        current: List<PlayRecord>,
        song: Song,
        nowMs: Long,
        limit: Int = LibrarySnapshot.MAX_RECENTS,
    ): List<PlayRecord> {
        if (song.id.isBlank()) return current
        val rest = current.filterNot { it.song.id == song.id }
        return (listOf(PlayRecord(song, nowMs)) + rest).take(limit)
    }

    fun newPlaylist(id: String, name: String, nowMs: Long): UserPlaylist =
        UserPlaylist(id = id, name = name, createdAt = nowMs, updatedAt = nowMs)

    fun renamePlaylist(current: List<UserPlaylist>, id: String, name: String, nowMs: Long): List<UserPlaylist> {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return current
        return current.map { if (it.id == id) it.copy(name = trimmed, updatedAt = nowMs) else it }
    }

    fun deletePlaylist(current: List<UserPlaylist>, id: String): List<UserPlaylist> =
        current.filterNot { it.id == id }

    /** 返回 null 表示"没加进去"（歌单不存在或这首歌已在里面），调用方据此给提示 */
    fun addToPlaylist(
        current: List<UserPlaylist>,
        playlistId: String,
        song: Song,
        nowMs: Long,
    ): List<UserPlaylist>? {
        if (song.id.isBlank()) return null
        val target = current.firstOrNull { it.id == playlistId } ?: return null
        if (target.songs.any { it.id == song.id }) return null
        val updated = target.copy(
            songs = target.songs + song,
            updatedAt = nowMs,
        )
        return current.map { if (it.id == playlistId) updated else it }
    }

    /**
     * 批量加入（"把整个在线歌单存进我的歌单"用）。
     *
     * 为什么要批量：单首调用会让 200 首歌触发 200 次落盘，
     * 既慢又容易在中途被杀进程打断。这里一次算出结果、一次写盘。
     *
     * 返回 null 表示歌单不存在；返回列表时，重复的歌会被跳过而不报错。
     */
    fun addAllToPlaylist(
        current: List<UserPlaylist>,
        playlistId: String,
        songs: List<Song>,
        nowMs: Long,
    ): List<UserPlaylist>? {
        val target = current.firstOrNull { it.id == playlistId } ?: return null
        val existing = target.songs.mapTo(HashSet()) { it.id }
        val added = songs.filter { it.id.isNotBlank() && existing.add(it.id) }
        if (added.isEmpty()) return current
        val updated = target.copy(
            songs = (target.songs + added).take(LibrarySnapshot.MAX_PLAYLIST_SONGS),
            updatedAt = nowMs,
        )
        return current.map { if (it.id == playlistId) updated else it }
    }

    fun removeFromPlaylist(
        current: List<UserPlaylist>,
        playlistId: String,
        songId: String,
        nowMs: Long,
    ): List<UserPlaylist> = current.map { p ->
        if (p.id != playlistId) {
            p
        } else {
            p.copy(
                songs = p.songs.filterNot { it.id == songId },
                updatedAt = nowMs,
            )
        }
    }

    // ---- DTO ↔ 领域模型 ----

    private fun Song.toDto() = SongDto(
        id = id,
        title = title,
        artist = artist,
        album = album,
        coverUrl = coverUrl,
        durationMs = durationMs,
        source = source.apiValue,
    )

    private fun SongDto.toDomainOrNull(): Song? {
        if (id.isBlank()) return null
        return Song(
            id = id,
            title = title,
            artist = artist,
            album = album?.ifBlank { null },
            coverUrl = coverUrl?.ifBlank { null },
            durationMs = durationMs.coerceAtLeast(0L),
            source = platformOf(source),
        )
    }

    /** 认不出来的平台代号一律按网易云：这是老数据的默认来源，也是最不容易出错的兜底 */
    private fun platformOf(apiValue: String): MusicPlatform =
        MusicPlatform.entries.firstOrNull { it.apiValue == apiValue } ?: MusicPlatform.NETEASE
}

@Serializable
internal data class LibraryDto(
    val version: Int = 1,
    val favorites: List<SongDto> = emptyList(),
    val recents: List<PlayDto> = emptyList(),
    val playlists: List<PlaylistDto> = emptyList(),
)

@Serializable
internal data class SongDto(
    val id: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val coverUrl: String? = null,
    val durationMs: Long = 0L,
    val source: String = "netease",
)

@Serializable
internal data class PlayDto(
    val song: SongDto,
    val playedAt: Long = 0L,
)

@Serializable
internal data class PlaylistDto(
    val id: String,
    val name: String,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val songs: List<SongDto> = emptyList(),
)

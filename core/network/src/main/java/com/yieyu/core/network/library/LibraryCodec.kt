package com.yieyu.core.network.library

import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.PlayRecord
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.network.persistence.SongDto
import com.yieyu.core.network.persistence.toDomainOrNull
import com.yieyu.core.network.persistence.toDto
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 用户库的 JSON 编解码 + 所有增删改的纯函数。为什么把逻辑单独放一个对象里：这些规则（去重、置顶、截断、
 * 清洗脏数据）是最容易出错、也最值得写单测的部分，而它们完全不需要 Android。 */
internal object LibraryCodec {

    /** 歌曲复合键：不同平台同 id 是两首歌，所有去重/查找都必须带平台 */
    fun keyOf(song: Song): Pair<String, String> = song.source.apiValue to song.id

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
                    customCoverPath = p.customCoverPath,
                )
            },
        ),
    )

    fun decode(raw: String?): LibrarySnapshot = decodeOrNull(raw) ?: LibrarySnapshot()

    /** 解码失败/版本太新返回 null，让存储层知道「盘上那份没读懂」，落盘前先备份原文，
     * 而不是直接拿空库覆盖掉（覆盖了就再也恢复不了）。 */
    fun decodeOrNull(raw: String?): LibrarySnapshot? {
        val dto = raw?.takeIf { it.isNotBlank() }?.let { text ->
            runCatching { json.decodeFromString<LibraryDto>(text) }.getOrNull()
        }?.takeIf { it.version <= VERSION }
            ?: return LibrarySnapshot().takeIf { raw.isNullOrBlank() }
        return sanitize(
            LibrarySnapshot(
                favorites = dto.favorites.mapNotNull { it.toDomainOrNull() },
                recents = dto.recents.mapNotNull { p ->
                    p.song.toDomainOrNull()?.let { PlayRecord(it, p.playedAt) }
                },
                playlists = dto.playlists.mapNotNull { p ->
                    val name = p.name.trim()
                        .takeIf { it.isNotEmpty() && p.id.isNotBlank() }
                        ?: return@mapNotNull null
                    UserPlaylist(
                        id = p.id,
                        name = name,
                        createdAt = p.createdAt,
                        updatedAt = p.updatedAt,
                        songs = p.songs.mapNotNull { it.toDomainOrNull() },
                        customCoverPath = p.customCoverPath?.takeIf { it.isNotBlank() },
                    )
                },
            ),
        )
    }

    /** 清洗：去重 + 截断。所有写入和读取都过一遍，保证内存里的快照永远是合法形状。这样 UI 层不用到处写防御性
     * 代码。 */
    fun sanitize(snapshot: LibrarySnapshot): LibrarySnapshot = LibrarySnapshot(
        favorites = snapshot.favorites
            .filter { it.id.isNotBlank() }
            .distinctBy { keyOf(it) }
            .take(LibrarySnapshot.MAX_FAVORITES),
        recents = snapshot.recents
            .filter { it.song.id.isNotBlank() }
            .map { it.copy(playedAt = it.playedAt.coerceAtLeast(0L)) }
            // 先按时间倒序再按歌去重：顺序不能只靠写入端保证，
            // 磁盘上的历史数据可能被降级、手改或旧版本写成别的顺序。
            .sortedByDescending { it.playedAt }
            .distinctBy { keyOf(it.song) }
            .take(LibrarySnapshot.MAX_RECENTS),
        playlists = snapshot.playlists
            .filter { it.id.isNotBlank() && it.name.isNotBlank() }
            .map { it.copy(name = it.name.trim().take(MAX_PLAYLIST_NAME)) }
            .distinctBy { it.id }
            .take(LibrarySnapshot.MAX_PLAYLISTS)
            .map { p ->
                p.copy(
                    customCoverPath = p.customCoverPath?.takeIf { it.isNotBlank() },
                    songs = p.songs.filter { it.id.isNotBlank() }
                        .distinctBy { keyOf(it) }
                        .take(LibrarySnapshot.MAX_PLAYLIST_SONGS),
                )
            },
    )

    private const val MAX_PLAYLIST_NAME = 100

    /** 收藏开关：已收藏则移除，未收藏则置顶（用户刚点的歌应该一眼看到）；
     * 合并"磁盘上已有的"与"内存里刚改的"两份快照。 */
    fun merge(disk: LibrarySnapshot, memory: LibrarySnapshot): LibrarySnapshot {
        val favoriteKeys = memory.favorites.map { keyOf(it) }.toSet()
        val playlistsIds = memory.playlists.map { it.id }.toSet()
        val favorites = memory.favorites + disk.favorites.filterNot { keyOf(it) in favoriteKeys }
        val playlists = memory.playlists + disk.playlists.filterNot { it.id in playlistsIds }
        val recents = (memory.recents + disk.recents)
            .distinctBy { keyOf(it.song) to it.playedAt }
            .sortedByDescending { it.playedAt }
            .take(LibrarySnapshot.MAX_RECENTS)
        return sanitize(LibrarySnapshot(favorites = favorites, recents = recents, playlists = playlists))
    }

    fun toggleFavorite(current: List<Song>, song: Song): List<Song> =
        song.takeIf { it.id.isNotBlank() }?.let { present ->
            val rest = current.filterNot { keyOf(it) == keyOf(present) }
            rest.takeIf { it.size < current.size } ?: (listOf(present) + rest)
        } ?: current

    /** 最近播放：同曲只留一条、时间刷新、置顶、截断 */
    fun addRecent(
        current: List<PlayRecord>,
        song: Song,
        nowMs: Long,
        limit: Int = LibrarySnapshot.MAX_RECENTS,
    ): List<PlayRecord> =
        song.takeIf { it.id.isNotBlank() }?.let { present ->
            val rest = current.filterNot { keyOf(it.song) == keyOf(present) }
            (listOf(PlayRecord(present, nowMs)) + rest).take(limit)
        } ?: current

    /** 从最近播放移除一条：按复合键删，只删这个平台的那首，不误伤同 id 的其它平台歌曲。删的是持久化数据本身（经
     * store 落盘），不是界面上先藏起来——藏起来的删法重启/刷新就会回弹。 */
    fun removeRecent(current: List<PlayRecord>, song: Song): List<PlayRecord> =
        current.filterNot { keyOf(it.song) == keyOf(song) }

    /** 清空最近播放：收藏与歌单不受影响 */
    fun clearRecents(): List<PlayRecord> = emptyList()

    fun newPlaylist(id: String, name: String, nowMs: Long): UserPlaylist =
        UserPlaylist(id = id, name = name.trim().take(MAX_PLAYLIST_NAME), createdAt = nowMs, updatedAt = nowMs)

    fun renamePlaylist(current: List<UserPlaylist>, id: String, name: String, nowMs: Long): List<UserPlaylist> =
        name.trim().takeIf { it.isNotEmpty() }?.let { trimmed ->
            current.mapPlaylist(id) { it.copy(name = trimmed, updatedAt = nowMs) }
        } ?: current

    fun deletePlaylist(current: List<UserPlaylist>, id: String): List<UserPlaylist> =
        current.filterNot { it.id == id }

    /** 设置/清除自定义封面路径（null = 恢复默认借首曲封面） */
    fun setPlaylistCover(
        current: List<UserPlaylist>,
        id: String,
        coverPath: String?,
        nowMs: Long,
    ): List<UserPlaylist> = current.mapPlaylist(id) { p ->
        p.copy(
            customCoverPath = coverPath?.takeIf { it.isNotBlank() },
            updatedAt = nowMs,
        )
    }

    /** 返回 null 表示"没加进去"（歌单不存在或这首歌已在里面），调用方据此给提示 */
    fun addToPlaylist(
        current: List<UserPlaylist>,
        playlistId: String,
        song: Song,
        nowMs: Long,
    ): List<UserPlaylist>? =
        current.firstOrNull { it.id == playlistId }
            // 歌单满了就如实返回 null：以前加进去再被 sanitize 截掉，UI 却报「已添加」
            ?.takeIf { target ->
                song.id.isNotBlank() &&
                    target.songs.none { keyOf(it) == keyOf(song) } &&
                    target.songs.size < LibrarySnapshot.MAX_PLAYLIST_SONGS
            }
            ?.let { target ->
                current.mapPlaylist(playlistId) {
                    target.copy(songs = target.songs + song, updatedAt = nowMs)
                }
            }

    /** 批量加入（"把整个在线歌单存进我的歌单"用）。为什么要批量：单首调用会让 200 首歌触发 200 次落盘，
     * 既慢又容易在中途被杀进程打断。 */
    fun addAllToPlaylist(
        current: List<UserPlaylist>,
        playlistId: String,
        songs: List<Song>,
        nowMs: Long,
    ): List<UserPlaylist>? {
        val target = current.firstOrNull { it.id == playlistId } ?: return null
        val existing = target.songs.mapTo(HashSet()) { keyOf(it) }
        val added = songs.filter { it.id.isNotBlank() && existing.add(keyOf(it)) }
        return current.mapPlaylist(playlistId) {
            target.copy(
                songs = (target.songs + added)
                    .take(LibrarySnapshot.MAX_PLAYLIST_SONGS),
                updatedAt = nowMs,
            )
        }.takeIf { added.isNotEmpty() } ?: current
    }

    fun removeFromPlaylist(
        current: List<UserPlaylist>,
        playlistId: String,
        songId: String,
        nowMs: Long,
    ): List<UserPlaylist> = removeFromPlaylist(current, playlistId, songId, null, nowMs)

    /** [source] 非 null 时按复合键删，只删该平台那首 */
    fun removeFromPlaylist(
        current: List<UserPlaylist>,
        playlistId: String,
        songId: String,
        source: com.yieyu.core.domain.repository.MusicPlatform?,
        nowMs: Long,
    ): List<UserPlaylist> = current.mapPlaylist(playlistId) { p ->
        p.copy(
            songs = p.songs.filterNot {
                it.id == songId && (source == null || it.source == source)
            },
            updatedAt = nowMs,
        )
    }

    /** 按 id 改一张歌单、其余原样：歌单增删改的统一形态 */
    private fun List<UserPlaylist>.mapPlaylist(
        id: String,
        transform: (UserPlaylist) -> UserPlaylist,
    ): List<UserPlaylist> = map { playlist ->
        playlist.takeIf { it.id != id } ?: transform(playlist)
    }

    // ---- DTO ↔ 领域模型 ----

}

@Serializable
internal data class LibraryDto(
    val version: Int = 1,
    val favorites: List<SongDto> = emptyList(),
    val recents: List<PlayDto> = emptyList(),
    val playlists: List<PlaylistDto> = emptyList(),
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
    /** 自定义封面本机路径；旧数据没有此字段为 null（加字段不升版本） */
    val customCoverPath: String? = null,
)

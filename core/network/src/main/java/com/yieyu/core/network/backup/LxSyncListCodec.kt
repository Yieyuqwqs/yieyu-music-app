package com.yieyu.core.network.backup

import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.LxSyncMode
import com.yieyu.core.domain.repository.MusicPlatform
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** LX 同步 list 模块的数据编解码：本机资料库 ⇄ LX `ListData` JSON （`{
 * defaultList, loveList, tempList, userList:[{id,name,list:[歌]}]}`）。 */
object LxSyncListCodec {

    /** 本 App 平台 → LX source 代码；表外平台 LX 不认，出站跳过 */
    private val codeOfPlatform = mapOf(
        MusicPlatform.NETEASE to "wy",
        MusicPlatform.QQ to "tx",
        MusicPlatform.KUGOU to "kg",
        MusicPlatform.KUWO to "kw",
    )

    data class EncodedListData(
        /** LX ListData JSON 文本（连接层加密前形态） */
        val json: String,
        val songCount: Int,
        /** LX 不认的平台被跳过的歌曲数，UI 必须明示，不静默丢 */
        val skippedUnsupportedCount: Int,
    )

    /** 本机资料库 → LX ListData。最近播放不进同步（LX 列表同步本就不带它） */
    fun encode(snapshot: LibrarySnapshot): EncodedListData {
        var skipped = 0
        var songs = 0
        fun encodeSongs(list: List<Song>): JsonArray = buildJsonArray {
            list.forEach { song ->
                val node = encodeSong(song)
                when (node) {
                    null -> skipped++
                    else -> {
                        songs++
                        add(node)
                    }
                }
            }
        }
        val root = buildJsonObject {
            putJsonArray("defaultList") {}
            put("loveList", encodeSongs(snapshot.favorites))
            putJsonArray("tempList") {}
            putJsonArray("userList") {
                snapshot.playlists.forEach { playlist ->
                    add(
                        buildJsonObject {
                            put("id", playlist.id)
                            put("name", playlist.name)
                            put("list", encodeSongs(playlist.songs))
                        },
                    )
                }
            }
        }
        return EncodedListData(root.toString(), songs, skipped)
    }

    /** LX ListData JSON → 导入数据（与文件导入同一结果类型，后续合并共用）。服务器下发空列表是合法状态（新账号），
     * 不按文件导入的「没歌即报错」处理：结构认得出是列表容器、只是没歌时返回空数据。 */
    fun decode(json: String): LxImportData =
        runCatching { LxPlaylistImport.parse(json) }.getOrElse { error ->
            // 有歌但全是不支持来源时 parse 也会抛：那种情况不许冒充空列表
            // 把跳过计数吞掉，原样抛给上层如实报
            val looksLikeListData = "\"source\"" !in json && listOf(
                "\"defaultList\"", "\"loveList\"", "\"userList\"",
            ).any { it in json }
            when {
                looksLikeListData -> LxImportData(
                    formatLabel = "LX 同步列表（空）",
                    playlists = emptyList(),
                    favorites = emptyList(),
                    skippedCount = 0,
                    unsupportedCount = 0,
                )
                else -> throw error
            }
        }

    /** 把服务器下发的列表按用户选的模式落到本机（纯函数，调用方整体 replaceSnapshot）。本机覆盖方向
     * （OVERWRITE_LOCAL_*）的动作在推送侧，本机数据不动；CANCEL 同理。 */
    fun applyRemote(
        current: LibrarySnapshot,
        remote: LxImportData,
        mode: LxSyncMode,
        nowMs: Long = System.currentTimeMillis(),
        newId: () -> String = { UUID.randomUUID().toString() },
    ): LibrarySnapshot = when (mode) {
        LxSyncMode.CANCEL,
        LxSyncMode.OVERWRITE_LOCAL_REMOTE,
        LxSyncMode.OVERWRITE_LOCAL_REMOTE_FULL,
        -> current

        LxSyncMode.MERGE_LOCAL_REMOTE,
        LxSyncMode.MERGE_REMOTE_LOCAL,
        LxSyncMode.OVERWRITE_REMOTE_LOCAL,
        -> LxPlaylistImport.mergeInto(current, remote, nowMs, newId).snapshot

        LxSyncMode.OVERWRITE_REMOTE_LOCAL_FULL -> current.copy(
            favorites = remote.favorites.take(LibrarySnapshot.MAX_FAVORITES),
            playlists = remote.playlists
                .take(LibrarySnapshot.MAX_PLAYLISTS)
                .map { playlist ->
                    UserPlaylist(
                        id = newId(),
                        name = playlist.name,
                        createdAt = nowMs,
                        updatedAt = nowMs,
                        songs = playlist.songs
                            .take(LibrarySnapshot.MAX_PLAYLIST_SONGS),
                    )
                },
        )
    }

    // ------------------------------------------------------------ 歌曲编码

    /** 一首歌 → LX musicInfo。 */
    private fun encodeSong(song: Song): JsonObject? {
        val code = codeOfPlatform[song.source] ?: return null
        return buildJsonObject {
            put("id", "${code}_${song.id}")
            put("name", song.title)
            put("singer", song.artist)
            put("source", code)
            put("interval", intervalOf(song.durationMs))
            putJsonObject("meta") {
                when (song.source) {
                    MusicPlatform.QQ -> {
                        put("songId", song.id)
                        song.platformAltId?.let { put("id", it) }
                    }
                    MusicPlatform.KUGOU -> {
                        put("hash", song.id)
                        song.platformAltId?.let { put("songId", it) }
                    }
                    else -> put("songId", song.id)
                }
                song.album?.let { put("albumName", it) }
                song.albumId?.let { put("albumId", it) }
                song.artistId?.let { put("singerId", it) }
                song.coverUrl?.let { put("picUrl", it) }
            }
        }
    }

    /** 毫秒 → LX 的 "mm:ss"；时长未知写空串（LX 读法认空，不编造 00:00） */
    private fun intervalOf(durationMs: Long): String {
        val totalSeconds = durationMs / 1000
        return when {
            totalSeconds <= 0 -> ""
            else -> "%02d:%02d".format(totalSeconds / 60, totalSeconds % 60)
        }
    }
}

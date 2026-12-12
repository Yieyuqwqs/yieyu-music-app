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

/**
 * LX 同步 list 模块的数据编解码：本机资料库 ⇄ LX `ListData` JSON
 * （`{defaultList, loveList, tempList, userList:[{id,name,list:[歌]}]}`）。
 *
 * 这是同步协议的**数据层预留**：纯编解码 + 纯合并，不联网、不碰解析/拉流。
 * 入站直接复用 [LxPlaylistImport] 的解析（同步下发的列表与 allData 备份的
 * list 段同形），出站按同一字段口径写回，保证「导出去的能被自己读回来」，
 * 也与 LX 桌面/移动端认的形态一致。连接层（握手/加密 RPC）尚未接通，
 * 见域层 LxSync.kt 与仓库根目录 LX-SYNC-SELFHOST.md。
 *
 * 口径如实标注：
 * - loveList ⇄ 本机收藏，userList ⇄ 自建歌单（歌单 id 原样带过去）；
 * - 本 App 没有 LX 的 defaultList（试听）/tempList（临时）概念，出站写空数组。
 *   合并模式下空数组不伤对面；但「完全以本机为准」会把对面的试听/临时
 *   列表一并清空，UI 在该模式下必须把这句说在前面；
 * - LX 只认 wy/tx/kg/kw（+mg/local，本 App 无对应平台）：哔哩/汽水/JOOX/
 *   番茄等本 App 独有平台的歌曲出站跳过并计数，绝不冒充别的平台塞过去；
 * - 入站沿用文件导入口径：mg/local 跳过计数、QQ 按 songmid 建引用
 *   （strMediaMid 本 App 无字段保存，计数明示）。
 */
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

    /**
     * LX ListData JSON → 导入数据（与文件导入同一结果类型，后续合并共用）。
     * 服务器下发空列表是合法状态（新账号），不按文件导入的「没歌即报错」
     * 处理：结构认得出是列表容器、只是没歌时返回空数据。
     */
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

    /**
     * 把服务器下发的列表按用户选的模式落到本机（纯函数，调用方整体
     * replaceSnapshot）。本机覆盖方向（OVERWRITE_LOCAL_*）的动作在推送侧，
     * 本机数据不动；CANCEL 同理。合并与非完全覆盖都走文件导入的
     * 同名合并（不删本机已有内容）；完全以服务器为准才整表替换，
     * 且保留本机最近播放（同步不带它，没理由顺手清掉）。
     *
     * 已知缺口：[LxImportedPlaylist] 不带 LX 歌单 id，入站对齐只能按名字
     * （与文件导入一致）。接通实时同步前应给它加 id 字段（加法、不破旧路），
     * 否则对面改名会被当成新歌单——见报告清单。
     */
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

    /**
     * 一首歌 → LX musicInfo。字段口径与 [LxPlaylistImport] 的读法严格镜像：
     * id 是 `代码_平台id`，meta 里按平台放播放层认的 id 形态
     * （tx 的 meta.songId 是 songmid、数字 songid 在 meta.id；
     * kg 的 meta.hash 是播放 id、album_audio_id 在 meta.songId）。
     * LX 不认的平台返回 null，由调用方计数。
     */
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

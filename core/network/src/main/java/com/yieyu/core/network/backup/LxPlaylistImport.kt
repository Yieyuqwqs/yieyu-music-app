package com.yieyu.core.network.backup

import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.normalizeMusicId
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.GZIPInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** LX 文件认不出/没有可导入歌曲，[message] 是可直接给用户看的人话 */
class LxPlaylistImportException(message: String) : Exception(message)

/** LX 文件里的一张歌单（已映射成本 App 的歌曲快照） */
data class LxImportedPlaylist(
    val name: String,
    val songs: List<Song>,
)

/**
 * LX Music 导出文件的解析结果：只提取歌单与收藏。
 *
 * allData 全量备份里的设置、自定义音源脚本、不喜欢列表、历史记录
 * 一律不读——脚本是可执行代码，跨 App 导入没有理由顺手带进来；
 * 设置口径两边也不通用。预览里会明说这一点。
 */
data class LxImportData(
    /** 认出的格式，如「LX 全部数据备份（allData_v3）」 */
    val formatLabel: String,
    val playlists: List<LxImportedPlaylist>,
    /** LX「我的收藏」（loveList）→ 本 App 收藏 */
    val favorites: List<Song>,
    /** 字段残缺/缺 id 被跳过的歌曲数 */
    val skippedCount: Int,
    /** 本 App 没有对应平台被跳过的歌曲数（咪咕 mg / 本地 local / 未知 source） */
    val unsupportedCount: Int,
    /** 带 strMediaMid 的 QQ 歌曲数（LX meta.strMediaMid，媒体 mid） */
    val qqStrMediaMidCount: Int = 0,
    /**
     * 其中 strMediaMid 与 songmid 不同的首数。歌曲引用按 songmid 建
     * （与本 App 既有 QQ 歌曲同形、可去重匹配）；strMediaMid 本 App
     * 歌曲模型没有对应字段，预览里明示，不假装已保存。
     */
    val qqStrMediaMidDiffCount: Int = 0,
) {
    val playlistSongCount: Int get() = playlists.sumOf { it.songs.size }
    val totalSongCount: Int get() = playlistSongCount + favorites.size
}

/**
 * LX Music（洛雪）歌单/备份文件导入：纯解析 + 纯合并，不联网、
 * 不碰解析/拉流层。导入进来的只是歌曲引用（平台 + id + 元数据快照），
 * 播放仍走既有链路。
 *
 * 认的形态（desktop 与 mobile 同一套导出格式，旧版字段一并兼容；
 * LX 导出共 7 种 type，逐种认、未知 type 再按结构兜底）：
 * - 全部列表：`{type:"playList_v2", data:[{id,name,list:[歌]}, …]}`
 *   （旧版 `playList` 同形、歌曲扁平字段）；列表 id 为 love 的是
 *   「我的收藏」进收藏，default/temp 是试听/临时列表；
 * - 单歌单：`{type:"playListPart_v2", data:{id,name,source,sourceListId,list:[歌]}}`，
 *   旧版 `playListPart` 歌曲是扁平字段，新版多一层 `meta`；
 *   `.lxmc` 是同一 JSON 的 gzip 压缩，`.json` 是明文，两种都认；
 * - 全部数据备份：`{type:"allData_v3", data:{list:{defaultList,loveList,
 *   tempList,userList:[…]}, setting, …}}`（allData_v2/allData 同理
 *   按结构认，不靠版本号卡）；
 * - 裸列表容器（老 playList.json）：根对象直接带
 *   defaultList/loveList/userList；
 * - 容错形态：根数组（歌单数组或歌曲数组）、`{name,list:[…]}` 单歌单对象、
 *   `{playlists:[…]}`、`data` 被二次 JSON 编码成字符串。
 *
 * source 映射：wy→网易云、tx→QQ、kg→酷狗、kw→酷我；
 * mg（咪咕）本 App 没有对应平台，跳过并计数明示，不冒充其他平台。
 * id 形态按平台取（与播放层口径一致，见 MusicPlatform.musicIdKind）：
 * wy/kw 取 meta.songId（数字）、tx 取 meta.songId 即 songmid
 * （大小写敏感，数字 songid 在 meta.id、只作 platformAltId；
 * meta.strMediaMid 是媒体 mid，与 songmid 多数不同，计数明示）、
 * kg 取 meta.hash（归一小写，meta.songId 即 album_audio_id 作
 * platformAltId）。
 */
object LxPlaylistImport {

    /** 与本 App 备份同一上限口径：正常歌单文件远小于此 */
    const val MAX_FILE_BYTES = 20 * 1024 * 1024
    private const val MAX_INFLATED_BYTES = 32 * 1024 * 1024
    private const val MAX_FIELD_CHARS = 512
    private const val MAX_COVER_CHARS = 2048
    private const val MAX_DEPTH = 4

    private val json = Json { ignoreUnknownKeys = true }

    // LX 导出 7 种 type：全部列表 / 单歌单 / 全部数据，各含旧版
    private val PLAY_LIST_TYPES = setOf("playList_v2", "playList")
    private val PLAY_LIST_PART_TYPES = setOf("playListPart_v2", "playListPart")
    private val ALL_DATA_TYPES = setOf("allData_v3", "allData_v2", "allData")

    private val platformOfCode = mapOf(
        "wy" to MusicPlatform.NETEASE,
        "netease" to MusicPlatform.NETEASE,
        "tx" to MusicPlatform.QQ,
        "qq" to MusicPlatform.QQ,
        "kg" to MusicPlatform.KUGOU,
        "kugou" to MusicPlatform.KUGOU,
        "kw" to MusicPlatform.KUWO,
        "kuwo" to MusicPlatform.KUWO,
    )

    /** 解析文件字节：gzip（.lxmc）与明文 JSON（.json）都认，BOM 容忍 */
    fun parse(bytes: ByteArray, fallbackName: String = "LX 导入歌单"): LxImportData {
        if (bytes.size > MAX_FILE_BYTES) {
            throw LxPlaylistImportException("文件太大了，不像 LX Music 的歌单/备份文件")
        }
        val plain = when {
            bytes.isGzip() -> gunzip(bytes)
                ?: throw LxPlaylistImportException("这个 .lxmc 文件解不开，可能已损坏")
            else -> bytes
        }
        return parse(plain.toString(Charsets.UTF_8), fallbackName)
    }

    /** 解析 JSON 文本（文件内容或用户粘贴的 LX 导出 JSON） */
    fun parse(text: String, fallbackName: String = "LX 导入歌单"): LxImportData {
        val cleaned = text.trim().trimStart('\uFEFF').trim()
        if (cleaned.isEmpty()) {
            throw LxPlaylistImportException("文件是空的，没有可导入的歌单")
        }
        val root = runCatching { json.parseToJsonElement(cleaned) }.getOrNull()
            ?: throw LxPlaylistImportException(
                "这不是 LX Music 导出的 JSON 文件（解析失败），" +
                    "请选 LX 里导出的歌单 .json/.lxmc 或全部数据备份文件",
            )
        val collector = Collector(fallbackName)
        collector.collect(root, depth = 0)
        return collector.result()
    }

    /** 文本看起来像 LX 导出 JSON（粘贴入口据此分流，不必先全量解析） */
    fun looksLikeLxJson(text: String): Boolean {
        val head = text.trimStart().take(4096)
        return (head.startsWith("{") || head.startsWith("[")) &&
            listOf("playList", "allData", "\"loveList\"", "\"userList\"")
                .any { it in text.take(64 * 1024) }
    }

    // ------------------------------------------------------------ 同步合并

    data class MergeOutcome(
        val snapshot: LibrarySnapshot,
        val addedFavorites: Int,
        val createdPlaylists: Int,
        val mergedPlaylists: Int,
        val addedSongs: Int,
        /** 歌单数已达上限、没能建出来的歌单数 */
        val skippedPlaylists: Int,
    )

    /**
     * 同步合并进现有资料库（不覆盖、不删除本机已有内容）：
     * 收藏取并集；歌单按名字对齐——同名歌单合并曲目（重复导入同一份
     * LX 文件只补新歌，不刷出一排副本），新名字才建新歌单。
     * 上限（歌单数/单歌单曲目/收藏数）与资料库清洗同一口径，
     * 计数按实际进库的条数算，不虚报。
     */
    fun mergeInto(
        current: LibrarySnapshot,
        data: LxImportData,
        nowMs: Long = System.currentTimeMillis(),
        newId: () -> String = { UUID.randomUUID().toString() },
    ): MergeOutcome {
        val favoriteKeys = current.favorites.mapTo(mutableSetOf()) { keyOf(it) }
        val newFavorites = data.favorites
            .filter { favoriteKeys.add(keyOf(it)) }
            .take((LibrarySnapshot.MAX_FAVORITES - current.favorites.size).coerceAtLeast(0))

        val playlists = current.playlists.toMutableList()
        val indexByName = playlists
            .mapIndexed { index, playlist -> nameKey(playlist.name) to index }
            .toMap().toMutableMap()
        var created = 0
        var merged = 0
        var addedSongs = 0
        var skippedPlaylists = 0
        for (imported in data.playlists) {
            val existingIndex = indexByName[nameKey(imported.name)]
            when {
                existingIndex != null -> {
                    val existing = playlists[existingIndex]
                    val keys = existing.songs.mapTo(mutableSetOf()) { keyOf(it) }
                    val additions = imported.songs
                        .filter { keys.add(keyOf(it)) }
                        .take(
                            (LibrarySnapshot.MAX_PLAYLIST_SONGS - existing.songs.size)
                                .coerceAtLeast(0),
                        )
                    if (additions.isNotEmpty()) {
                        playlists[existingIndex] = existing.copy(
                            songs = existing.songs + additions,
                            updatedAt = nowMs,
                        )
                        merged++
                        addedSongs += additions.size
                    }
                }
                playlists.size < LibrarySnapshot.MAX_PLAYLISTS -> {
                    val songs = imported.songs.take(LibrarySnapshot.MAX_PLAYLIST_SONGS)
                    indexByName[nameKey(imported.name)] = playlists.size
                    playlists += UserPlaylist(
                        id = newId(),
                        name = imported.name,
                        createdAt = nowMs,
                        updatedAt = nowMs,
                        songs = songs,
                    )
                    created++
                    addedSongs += songs.size
                }
                else -> skippedPlaylists++
            }
        }
        return MergeOutcome(
            snapshot = current.copy(
                favorites = current.favorites + newFavorites,
                playlists = playlists,
            ),
            addedFavorites = newFavorites.size,
            createdPlaylists = created,
            mergedPlaylists = merged,
            addedSongs = addedSongs,
            skippedPlaylists = skippedPlaylists,
        )
    }

    private fun keyOf(song: Song): Pair<String, String> = song.source.apiValue to song.id

    private fun nameKey(name: String): String = name.trim().lowercase()

    // ------------------------------------------------------------ 结构收集

    private class Collector(private val fallbackName: String) {
        private var formatLabel: String? = null
        private val playlistsByName = LinkedHashMap<String, MutableList<Song>>()
        private val playlistNames = LinkedHashMap<String, String>()
        private val favorites = mutableListOf<Song>()
        private var skipped = 0
        private var unsupported = 0
        private var qqStrMediaMid = 0
        private var qqStrMediaMidDiff = 0
        private var unnamedCount = 0

        fun result(): LxImportData {
            val data = LxImportData(
                formatLabel = formatLabel ?: "LX 歌单 JSON",
                playlists = playlistsByName.map { (key, songs) ->
                    LxImportedPlaylist(
                        name = playlistNames.getValue(key),
                        songs = songs.distinctBy { it.source.apiValue to it.id },
                    )
                },
                favorites = favorites.distinctBy { it.source.apiValue to it.id },
                skippedCount = skipped,
                unsupportedCount = unsupported,
                qqStrMediaMidCount = qqStrMediaMid,
                qqStrMediaMidDiffCount = qqStrMediaMidDiff,
            )
            if (data.totalSongCount == 0) {
                throw LxPlaylistImportException(
                    buildString {
                        append("这个文件里没有能导入的歌曲")
                        if (unsupported > 0) {
                            append("（$unsupported 首是咪咕/本地等本 App 没有对应平台的来源）")
                        }
                        if (skipped > 0) append("（$skipped 首字段残缺被跳过）")
                        append("。确认这是 LX Music 导出的歌单或全部数据备份文件")
                    },
                )
            }
            return data
        }

        fun collect(node: JsonElement, depth: Int) {
            if (depth > MAX_DEPTH) return
            when (node) {
                is JsonArray -> collectArray(node, depth)
                is JsonObject -> collectObject(node, depth)
                else -> Unit
            }
        }

        private fun collectArray(array: JsonArray, depth: Int) {
            val objects = array.filterIsInstance<JsonObject>()
            when {
                objects.isEmpty() -> Unit
                objects.any { it.songsArray() != null } ->
                    objects.forEach { collectObject(it, depth + 1) }
                else -> addPlaylist(fallbackName, array)
            }
        }

        private fun collectObject(obj: JsonObject, depth: Int) {
            val type = obj.str("type")
            val data = obj["data"]
            when {
                // data 被二次编码成 JSON 字符串的导出形态
                data is JsonPrimitive && data.isString ->
                    runCatching { json.parseToJsonElement(data.content) }
                        .getOrNull()?.let { collect(it, depth + 1) }
                type in PLAY_LIST_PART_TYPES -> {
                    formatLabel = "LX 单歌单导出（$type）"
                    (data as? JsonObject)?.let { addPlaylistNode(it, fallbackName) }
                }
                type in PLAY_LIST_TYPES -> {
                    formatLabel = "LX 全部列表导出（$type）"
                    when (data) {
                        is JsonArray -> data.filterIsInstance<JsonObject>()
                            .forEach { addPlaylistNode(it, fallbackName) }
                        is JsonObject -> collectAllData(data)
                        else -> Unit
                    }
                }
                type in ALL_DATA_TYPES -> {
                    formatLabel = "LX 全部数据备份（$type）"
                    collectAllData(data as? JsonObject ?: obj)
                }
                obj.isListContainer() -> collectAllData(obj)
                data is JsonObject && data.isListContainer() -> collectAllData(data)
                data != null && (data is JsonArray || data is JsonObject) ->
                    collect(data, depth + 1)
                obj.songsArray() != null -> addPlaylistNode(obj, fallbackName)
                else -> listOf("playlists", "userList", "userLists")
                    .firstNotNullOfOrNull { obj[it] as? JsonArray }
                    ?.let { collectArray(it, depth + 1) }
            }
        }

        /** allData / 裸列表容器：loveList 进收藏，其余列表进歌单 */
        private fun collectAllData(container: JsonObject) {
            formatLabel = formatLabel ?: "LX 全部数据/列表备份"
            val lists = container.obj("list") ?: container.obj("listData") ?: container
            lists["loveList"]?.let { addSongs(favorites, nodeSongs(it)) }
            lists["defaultList"]?.let { addPlaylistNode(it, "LX 试听列表", skipIfEmpty = true) }
            lists["tempList"]?.let { addPlaylistNode(it, "LX 临时列表", skipIfEmpty = true) }
            when (val userList = lists["userList"] ?: lists["userLists"]) {
                is JsonArray -> userList.filterIsInstance<JsonObject>()
                    .forEach { addPlaylistNode(it, fallbackName) }
                // 老形态 userList 是 id→歌单 的对象表
                is JsonObject -> userList.values.filterIsInstance<JsonObject>()
                    .forEach { addPlaylistNode(it, fallbackName) }
                else -> Unit
            }
            (container["playlists"] as? JsonArray)
                ?.filterIsInstance<JsonObject>()
                ?.forEach { addPlaylistNode(it, fallbackName) }
        }

        private fun addPlaylistNode(
            node: JsonElement,
            fallback: String,
            skipIfEmpty: Boolean = false,
        ) {
            val songs = nodeSongs(node)
            if (skipIfEmpty && songs.isNullOrEmpty()) return
            val nodeObj = node as? JsonObject
            // 列表 id 是语义：love 是「我的收藏」进收藏，不建同名歌单；
            // default/temp 空时不建（试听/临时列表没歌没必要留空单）
            when (nodeObj?.str("id")) {
                "love" -> addSongs(favorites, songs)
                "default", "temp" -> if (!songs.isNullOrEmpty()) {
                    addPlaylist(
                        nodeObj.str("name", "title") ?: fallback,
                        songs,
                    )
                }
                else -> addPlaylist(
                    nodeObj?.str("name", "title") ?: fallback,
                    songs ?: JsonArray(emptyList()),
                )
            }
        }

        private fun addPlaylist(rawName: String, songs: JsonArray) {
            val name = rawName.trim().take(100).ifBlank {
                unnamedCount++
                if (unnamedCount == 1) fallbackName else "$fallbackName $unnamedCount"
            }
            val key = nameKey(name)
            playlistNames.putIfAbsent(key, name)
            addSongs(playlistsByName.getOrPut(key) { mutableListOf() }, songs)
        }

        private fun addSongs(target: MutableList<Song>, songs: JsonArray?) {
            songs?.forEach { element ->
                val parsed = (element as? JsonObject)?.let { parseSong(it) }
                if (parsed?.strMediaMid != null) {
                    qqStrMediaMid++
                    if (parsed.strMediaMid != parsed.song?.id) qqStrMediaMidDiff++
                }
                when {
                    parsed?.song != null -> target += parsed.song
                    parsed?.unsupported == true -> unsupported++
                    else -> skipped++
                }
            }
        }
    }

    /** 歌单节点 → 歌曲数组：节点本身是数组，或带 list/songs/tracks 字段 */
    private fun nodeSongs(node: JsonElement): JsonArray? = when (node) {
        is JsonArray -> node
        is JsonObject -> node.songsArray()
        else -> null
    }

    private fun JsonObject.songsArray(): JsonArray? =
        listOf("list", "songs", "tracks")
            .firstNotNullOfOrNull { this[it] as? JsonArray }

    private fun JsonObject.isListContainer(): Boolean =
        listOf("defaultList", "loveList", "tempList", "userList", "userLists")
            .any { it in this }

    // ------------------------------------------------------------ 歌曲映射

    private data class ParsedSong(
        val song: Song?,
        val unsupported: Boolean = false,
        val strMediaMid: String? = null,
    )

    private fun parseSong(obj: JsonObject): ParsedSong {
        val meta = obj.obj("meta") ?: JsonObject(emptyMap())
        // source 缺失时从 id 前缀认（老数据 id 形如 wy_123456 / tx_0039…）
        val rawId = firstOf(obj.str("id"), meta.str("id"))
        val code = firstOf(obj.str("source"), meta.str("source"))
            ?.lowercase()
            ?: rawId?.substringBefore('_', "")?.lowercase()?.takeIf { it.isNotEmpty() }
        val platform = code?.let { platformOfCode[it] }
            ?: return ParsedSong(null, unsupported = code != null)
        val title = firstOf(obj.str("name", "title", "songName"), meta.str("name"))
            ?: return ParsedSong(null)
        val id = songIdOf(platform, obj, meta, rawId) ?: return ParsedSong(null)
        return ParsedSong(
            Song(
                id = platform.normalizeMusicId(id),
                title = title.take(MAX_FIELD_CHARS),
                artist = artistOf(obj, meta).take(MAX_FIELD_CHARS),
                album = firstOf(
                    meta.str("albumName"),
                    obj.str("albumName"),
                    obj.obj("album")?.str("name"),
                    obj.str("album"),
                )?.take(MAX_FIELD_CHARS),
                albumId = firstOf(
                    meta.str("albumId", "albumMid"),
                    obj.str("albumId", "albumMid", "album_id"),
                )?.take(MAX_FIELD_CHARS),
                artistId = firstOf(
                    meta.str("singerId", "artistId"),
                    obj.str("singerId", "artistId"),
                )?.take(MAX_FIELD_CHARS),
                coverUrl = coverOf(obj, meta),
                durationMs = durationMsOf(obj, meta),
                source = platform,
                platformAltId = altIdOf(platform, obj, meta, id),
            ),
            strMediaMid = if (platform == MusicPlatform.QQ) {
                firstOf(meta.str("strMediaMid"), obj.str("strMediaMid"))
            } else {
                null
            },
        )
    }

    /**
     * 按平台取播放层认的 id 形态。tx 只认 songmid 形态（非纯数字）：
     * 只有数字 songid 的条目拿去解析必然失败，宁可跳过计数也不造假引用。
     */
    private fun songIdOf(
        platform: MusicPlatform,
        obj: JsonObject,
        meta: JsonObject,
        rawId: String?,
    ): String? {
        val bareId = rawId?.removePrefix("${codeOf(platform)}_")
        val candidates = when (platform) {
            MusicPlatform.QQ -> listOf(
                obj.str("songmid"), meta.str("songmid", "mid"),
                bareId, meta.str("songId"), obj.str("songId"),
            )
            MusicPlatform.KUGOU -> listOf(
                meta.str("hash"), obj.str("hash"), bareId,
                meta.str("songId"), obj.str("songId"),
            )
            else -> listOf(
                meta.str("songId"), obj.str("songId", "songmid"), bareId,
            )
        }
        return candidates.firstNotNullOfOrNull { candidate ->
            candidate?.let { cleanNumericId(it) }
                ?.takeIf { platform != MusicPlatform.QQ || !it.all(Char::isDigit) }
                ?.take(MAX_FIELD_CHARS)
        }
    }

    /** 第二种 id 形态：QQ 数字 songid、酷狗 album_audio_id（评论等附属接口用） */
    private fun altIdOf(
        platform: MusicPlatform,
        obj: JsonObject,
        meta: JsonObject,
        id: String,
    ): String? = when (platform) {
        // QQ 数字 songid 在 meta.id（meta.songId 是 songmid 本身）
        MusicPlatform.QQ -> listOf(
            meta.str("id"), obj.str("songid"),
            meta.str("songId"), obj.str("songId"),
        )
        // 酷狗 album_audio_id 在 meta.songId（meta.hash 才是播放 id）
        MusicPlatform.KUGOU -> listOf(
            meta.str("albumAudioId", "album_audio_id"),
            obj.str("albumAudioId", "album_audio_id"),
            meta.str("songId"), obj.str("songId"),
        )
        else -> emptyList()
    }.firstNotNullOfOrNull { it?.let(::cleanNumericId) }
        ?.takeIf { it != id && it.all(Char::isDigit) }
        ?.take(MAX_FIELD_CHARS)

    private fun codeOf(platform: MusicPlatform): String = when (platform) {
        MusicPlatform.NETEASE -> "wy"
        MusicPlatform.QQ -> "tx"
        MusicPlatform.KUGOU -> "kg"
        MusicPlatform.KUWO -> "kw"
        else -> ""
    }

    /** 数字 id 被 JSON 写成 123456.0 / 1.23456E7 时还原成整数字符串 */
    private fun cleanNumericId(raw: String): String {
        val value = raw.trim()
        val asDouble = value.toDoubleOrNull() ?: return value
        return if (value.any { it in ".eE" } && asDouble == asDouble.toLong().toDouble()) {
            asDouble.toLong().toString()
        } else {
            value
        }
    }

    private fun artistOf(obj: JsonObject, meta: JsonObject): String =
        firstOf(obj.str("singer", "artist", "singerName"), meta.str("singer"))
            ?: listOf("singers", "artists", "ar")
                .firstNotNullOfOrNull { key ->
                    (obj[key] as? JsonArray)
                        ?.mapNotNull { item ->
                            (item as? JsonPrimitive)?.contentOrNull
                                ?: (item as? JsonObject)?.str("name")
                        }
                        ?.filter { it.isNotBlank() }
                        ?.joinToString("、")
                        ?.takeIf { it.isNotBlank() }
                }
            ?: ""

    private fun coverOf(obj: JsonObject, meta: JsonObject): String? =
        firstOf(
            meta.str("picUrl", "img", "cover"),
            obj.str("img", "picUrl", "pic", "cover", "coverUrl", "albumPic"),
        )?.let { url ->
            when {
                url.startsWith("https://") || url.startsWith("http://") -> url
                url.startsWith("//") -> "https:$url"
                else -> null
            }
        }?.take(MAX_COVER_CHARS)

    /** interval 是 "mm:ss"（或 "hh:mm:ss"）；数字形态按量级分秒/毫秒 */
    private fun durationMsOf(obj: JsonObject, meta: JsonObject): Long {
        val explicitMs = firstOf(obj.str("durationMs"), meta.str("durationMs"))
            ?.toLongOrNull()
        if (explicitMs != null) return explicitMs.coerceAtLeast(0L)
        val raw = firstOf(
            obj.str("interval", "duration", "dt"),
            meta.str("interval", "duration"),
        ) ?: return 0L
        val parts = raw.split(':').map { it.trim().toLongOrNull() }
        return when {
            parts.size in 2..3 && parts.all { it != null } ->
                parts.fold(0L) { acc, part -> acc * 60 + (part ?: 0L) } * 1000L
            else -> raw.toDoubleOrNull()?.let { value ->
                if (value < 10_000) (value * 1000).toLong() else value.toLong()
            }?.coerceAtLeast(0L) ?: 0L
        }
    }

    // ------------------------------------------------------------ 小工具

    private fun firstOf(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }?.trim()

    /** 字段读成字符串：数字/布尔也认，空白与字面 "null" 当缺失 */
    private fun JsonObject.str(vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key ->
            (this[key] as? JsonPrimitive)?.contentOrNull
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it != "null" }
        }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun ByteArray.isGzip(): Boolean =
        size >= 2 && this[0] == 0x1F.toByte() && this[1] == 0x8B.toByte()

    /** .lxmc 解压：限长读，解压炸弹/损坏文件返回 null 不抛 */
    private fun gunzip(bytes: ByteArray): ByteArray? = runCatching {
        GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(chunk)
                if (read < 0) break
                out.write(chunk, 0, read)
                if (out.size() > MAX_INFLATED_BYTES) return null
            }
            out.toByteArray()
        }
    }.getOrNull()
}

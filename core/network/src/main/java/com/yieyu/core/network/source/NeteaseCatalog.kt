package com.yieyu.core.network.source

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * 在线目录（歌单 / 榜单 / 专辑 / 歌手）的网络结果与解析。
 *
 * 解析全部是文件级纯函数，理由和 [parseSearch] 一样：真实 JSON 里字段时有时无
 * （有的歌 `picUrl` 是空串、有的专辑没有 `songs`），这些分支必须能单测，
 * 不能只在真机上撞。
 *
 * 实测（2026-11-29，本机 curl）：
 * - `/api/v6/playlist/detail` 只回 10 首，但 `trackIds` 是全量
 * - `/api/playlist/track/all` 返回 code 404（要登录）→ 所以走 trackIds 分批补详情
 * - `/api/song/detail?ids=[...]` 50 个 id 稳定回 50 首
 */

/** 歌单元信息 + 全量 trackIds */
data class NeteasePlaylistDetail(
    val id: String,
    val name: String,
    val cover: String?,
    val description: String?,
    val trackCount: Int,
    val playCount: Long,
    val creator: String?,
    val trackIds: List<String>,
)

/** 榜单条目 */
data class NeteaseChart(
    val id: String,
    val name: String,
    val cover: String?,
    val updateFrequency: String?,
)

/** 专辑摘要 */
data class NeteaseAlbumMeta(
    val id: String,
    val name: String,
    val cover: String?,
    val publishYear: String?,
)

/** 专辑详情（含曲目） */
data class NeteaseAlbumDetail(
    val id: String,
    val name: String,
    val cover: String?,
    val artist: String?,
    val publishYear: String?,
    val songs: List<NeteaseSong>,
)

/** 歌手详情（热门歌曲 + 专辑） */
data class NeteaseArtistDetail(
    val id: String,
    val name: String,
    val avatar: String?,
    val albumCount: Int,
    val hotSongs: List<NeteaseSong>,
)

// ---------------------------------------------------------------- 解析

internal fun parsePlaylistDetail(body: JsonObject): NeteasePlaylistDetail? {
    val p = body["playlist"] as? JsonObject ?: return null
    val id = p.str("id") ?: return null
    val trackIds = (p["trackIds"] as? JsonArray)
        ?.mapNotNull { (it as? JsonObject)?.str("id") }
        .orEmpty()
    return NeteasePlaylistDetail(
        id = id,
        name = p.str("name").orEmpty(),
        cover = p.str("coverImgUrl")?.takeIf { it.isNotBlank() },
        description = p.str("description")?.takeIf { it.isNotBlank() },
        trackCount = p.int("trackCount") ?: trackIds.size,
        playCount = p.long("playCount") ?: 0L,
        creator = ((p["creator"] as? JsonObject)?.str("nickname"))?.takeIf { it.isNotBlank() },
        trackIds = trackIds,
    )
}

/**
 * 歌曲详情列表。
 *
 * 兼容两套字段名：老接口给 `artists` / `album`，新接口给 `ar` / `al`。
 * 这里都试一遍——只有真机上才知道当前拿到的是哪套，写死一套迟早踩空。
 */
internal fun parseSongsByIds(body: JsonObject): List<NeteaseSong> {
    val array = body["songs"] as? JsonArray ?: return emptyList()
    return parseSongArray(array)
}

/**
 * 歌曲数组 → 中间模型。
 *
 * 兼容两套字段名：老接口给 `artists` / `album`，新接口给 `ar` / `al`。
 * 批量详情（songs）和歌手热门（hotSongs）共用这一段——同一套兼容逻辑写两遍，
 * 迟早只改了一边。
 */
private fun parseSongArray(array: JsonArray): List<NeteaseSong> = array.mapNotNull { element ->
    val item = element as? JsonObject ?: return@mapNotNull null
    val id = item.str("id") ?: return@mapNotNull null
    val name = item.str("name") ?: return@mapNotNull null
    val artists = (item["artists"] as? JsonArray ?: item["ar"] as? JsonArray)
        ?.mapNotNull { a -> (a as? JsonObject)?.str("name") }
        ?.filter { it.isNotBlank() }
        .orEmpty()
    val album = item["album"] as? JsonObject ?: item["al"] as? JsonObject
    NeteaseSong(
        id = id,
        name = name,
        artist = artists.joinToString("/"),
        album = album?.str("name")?.takeIf { it.isNotBlank() },
        cover = album?.str("picUrl")?.takeIf { it.isNotBlank() },
        durationMs = item.long("dt") ?: item.long("duration") ?: 0L,
    )
}

internal fun parseToplists(body: JsonObject): List<NeteaseChart> {
    val array = body["list"] as? JsonArray ?: return emptyList()
    return array.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item.str("id") ?: return@mapNotNull null
        val name = item.str("name") ?: return@mapNotNull null
        NeteaseChart(
            id = id,
            name = name,
            cover = item.str("coverImgUrl")?.takeIf { it.isNotBlank() },
            updateFrequency = item.str("updateFrequency")?.takeIf { it.isNotBlank() },
        )
    }
}

internal fun parsePersonalizedPlaylists(body: JsonObject): List<NeteasePlaylistDetail> {
    // 这个接口回的是 result 数组，条目本身就是歌单元信息（没有 trackIds）
    val array = body["result"] as? JsonArray ?: return emptyList()
    return array.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item.str("id") ?: return@mapNotNull null
        val name = item.str("name") ?: return@mapNotNull null
        NeteasePlaylistDetail(
            id = id,
            name = name,
            cover = item.str("picUrl")?.takeIf { it.isNotBlank() },
            description = item.str("copywriter")?.takeIf { it.isNotBlank() },
            trackCount = item.int("trackCount") ?: 0,
            playCount = item.long("playCount") ?: 0L,
            creator = null,
            trackIds = emptyList(),
        )
    }
}

internal fun parseAlbumDetail(body: JsonObject): NeteaseAlbumDetail? {
    val a = body["album"] as? JsonObject ?: return null
    val id = a.str("id") ?: return null
    val songs = (a["songs"] as? JsonArray)
        ?.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val songId = item.str("id") ?: return@mapNotNull null
            val name = item.str("name") ?: return@mapNotNull null
            val artists = (item["ar"] as? JsonArray ?: item["artists"] as? JsonArray)
                ?.mapNotNull { x -> (x as? JsonObject)?.str("name") }
                ?.filter { it.isNotBlank() }
                .orEmpty()
            NeteaseSong(
                id = songId,
                name = name,
                artist = artists.joinToString("/"),
                album = a.str("name"),
                cover = a.str("picUrl")?.takeIf { it.isNotBlank() },
                durationMs = item.long("dt") ?: item.long("duration") ?: 0L,
            )
        }
        .orEmpty()
    return NeteaseAlbumDetail(
        id = id,
        name = a.str("name").orEmpty(),
        cover = a.str("picUrl")?.takeIf { it.isNotBlank() },
        artist = ((a["artist"] as? JsonObject)?.str("name"))?.takeIf { it.isNotBlank() },
        publishYear = a.long("publishTime")?.let { formatYear(it) },
        songs = songs,
    )
}

internal fun parseArtistDetail(body: JsonObject): NeteaseArtistDetail? {
    val artist = body["artist"] as? JsonObject ?: return null
    val id = artist.str("id") ?: return null
    // 注意字段名：这个接口把热门歌曲放在 hotSongs 里。写成 songs 的话，
    // 歌手页会"永远没有歌"，而且不会报错——是最难查的一类问题。
    val hotSongs = (body["hotSongs"] as? JsonArray)?.let { parseSongArray(it) }.orEmpty()
    return NeteaseArtistDetail(
        id = id,
        name = artist.str("name").orEmpty(),
        avatar = artist.str("picUrl")?.takeIf { it.isNotBlank() },
        albumCount = artist.int("albumSize") ?: 0,
        hotSongs = hotSongs,
    )
}

internal fun parseArtistAlbums(body: JsonObject): List<NeteaseAlbumMeta> {
    val array = (body["hotAlbums"] as? JsonArray) ?: (body["albums"] as? JsonArray) ?: return emptyList()
    return array.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item.str("id") ?: return@mapNotNull null
        val name = item.str("name") ?: return@mapNotNull null
        NeteaseAlbumMeta(
            id = id,
            name = name,
            cover = item.str("picUrl")?.takeIf { it.isNotBlank() },
            publishYear = item.long("publishTime")?.let { formatYear(it) },
        )
    }
}

/**
 * 毫秒时间戳 → "2019"。
 *
 * 用 Calendar 而不是"除以一年的毫秒数"：后者在闰年边界会差一年，
 * 而这是用户会拿来对年份的东西。也不用 java.time —— minSdk 是 24，
 * 那套 API 要开脱糖，为一个年份不值当。
 */
private fun formatYear(epochMs: Long): String? {
    if (epochMs <= 0L) return null
    val calendar = java.util.GregorianCalendar()
    calendar.timeInMillis = epochMs
    return calendar.get(java.util.Calendar.YEAR).toString()
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

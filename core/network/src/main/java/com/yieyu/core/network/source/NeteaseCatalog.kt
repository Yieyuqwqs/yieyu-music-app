package com.yieyu.core.network.source

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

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
    val artistId: String? = null,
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
        // 同一首歌在歌单里出现两次时去重：重复 id 会让列表 key 撞车、分页也错位
        .distinct()
    return NeteasePlaylistDetail(
        id = id,
        name = p.str("name").orEmpty(),
        cover = p.str("coverImgUrl")?.takeIf { it.isNotBlank() }?.let { SourceProtocol.toHttps(it) },
        description = p.str("description")?.takeIf { it.isNotBlank() },
        trackCount = (p.int("trackCount") ?: trackIds.size).coerceAtLeast(0),
        playCount = (p.long("playCount") ?: 0L).coerceAtLeast(0L),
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
    val name = item.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
    val artistItems = (item["artists"] as? JsonArray ?: item["ar"] as? JsonArray)
        ?.mapNotNull { it as? JsonObject }.orEmpty()
    val artists = artistItems.mapNotNull { it.str("name") }.filter { it.isNotBlank() }
    val album = item["album"] as? JsonObject ?: item["al"] as? JsonObject
    NeteaseSong(
        id = id,
        name = name,
        artist = artists.joinToString("/"),
        artists = artists,
        album = album?.str("name")?.takeIf { it.isNotBlank() },
        albumId = album?.str("id")?.takeIf { it != "0" },
        artistId = artistItems.firstOrNull()?.str("id")?.takeIf { it != "0" },
        cover = album?.str("picUrl")?.takeIf { it.isNotBlank() }?.let { SourceProtocol.toHttps(it) },
        durationMs = (item.long("dt") ?: item.long("duration") ?: 0L).coerceAtLeast(0L),
        releaseYear = album?.long("publishTime")?.let { yearOfEpochMs(it) },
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
            cover = item.str("coverImgUrl")?.takeIf { it.isNotBlank() }?.let { SourceProtocol.toHttps(it) },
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
            cover = item.str("picUrl")?.takeIf { it.isNotBlank() }?.let { SourceProtocol.toHttps(it) },
            description = item.str("copywriter")?.takeIf { it.isNotBlank() },
            trackCount = (item.int("trackCount") ?: 0).coerceAtLeast(0),
            playCount = (item.long("playCount") ?: 0L).coerceAtLeast(0L),
            creator = null,
            trackIds = emptyList(),
        )
    }
}

internal fun parseAlbumDetail(body: JsonObject): NeteaseAlbumDetail? {
    val a = body["album"] as? JsonObject ?: return null
    val id = a.str("id") ?: return null
    // 老接口曲目在 album.songs，新接口 /api/v1/album 曲目在顶层 songs，两种都认
    val songs = ((a["songs"] as? JsonArray) ?: (body["songs"] as? JsonArray))
        ?.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val songId = item.str("id") ?: return@mapNotNull null
            val name = item.str("name") ?: return@mapNotNull null
            val artistItems = (item["ar"] as? JsonArray ?: item["artists"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject }.orEmpty()
            val artists = artistItems.mapNotNull { it.str("name") }.filter { it.isNotBlank() }
            // 曲目自带 al 时以它为准，没有就用专辑本身的 id/名
            val trackAlbum = item["al"] as? JsonObject ?: item["album"] as? JsonObject
            NeteaseSong(
                id = songId,
                name = name,
                artist = artists.joinToString("/"),
                artists = artists,
                album = trackAlbum?.str("name") ?: a.str("name"),
                albumId = trackAlbum?.str("id")?.takeIf { it != "0" } ?: id,
                artistId = artistItems.firstOrNull()?.str("id")?.takeIf { it != "0" },
                cover = a.str("picUrl")?.takeIf { it.isNotBlank() }?.let { SourceProtocol.toHttps(it) },
                durationMs = (item.long("dt") ?: item.long("duration") ?: 0L).coerceAtLeast(0L),
                // 专辑页曲目年份 = 专辑发行年（真元数据）；曲目自带专辑时优先它自己的
                releaseYear = trackAlbum?.long("publishTime")?.let { yearOfEpochMs(it) }
                    ?: a.long("publishTime")?.let { yearOfEpochMs(it) },
            )
        }
        .orEmpty()
        .distinctBy { it.id }
    return NeteaseAlbumDetail(
        id = id,
        name = a.str("name").orEmpty(),
        cover = a.str("picUrl")?.takeIf { it.isNotBlank() }?.let { SourceProtocol.toHttps(it) },
        artist = ((a["artist"] as? JsonObject)?.str("name"))?.takeIf { it.isNotBlank() },
        publishYear = a.long("publishTime")?.let { formatYear(it) },
        songs = songs,
        artistId = ((a["artist"] as? JsonObject)?.str("id"))?.takeIf { it != "0" }
            ?: songs.firstOrNull()?.artistId,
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
        avatar = artist.str("picUrl")?.takeIf { it.isNotBlank() }?.let { SourceProtocol.toHttps(it) },
        albumCount = (artist.int("albumSize") ?: 0).coerceAtLeast(0),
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
            cover = item.str("picUrl")?.takeIf { it.isNotBlank() }?.let { SourceProtocol.toHttps(it) },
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
/** 毫秒时间戳 → 年份 Int（时光机用）；口径与 [formatYear] 一致 */
internal fun yearOfEpochMs(epochMs: Long): Int? =
    formatYear(epochMs)?.toIntOrNull()

private fun formatYear(epochMs: Long): String? {
    if (epochMs <= 0L) return null
    val calendar = java.util.GregorianCalendar()
    calendar.timeInMillis = epochMs
    val year = calendar.get(java.util.Calendar.YEAR)
    // 服务端偶尔给秒级时间戳或 0 附近的值，算出 1970/五位数年份不如不显示
    return if (year in 1900..2100) year.toString() else null
}

// JSON 取值扩展（str/int/long）复用 ResolveClient.kt 里已有的 internal 版本：
// 同包再写一份会构成重载歧义，编译直接失败。

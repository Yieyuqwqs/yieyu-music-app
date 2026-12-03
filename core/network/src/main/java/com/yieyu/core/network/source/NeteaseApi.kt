package com.yieyu.core.network.source

import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** 客户端搜到的一首歌（网易云公开接口的字段已归一） */
data class NeteaseSong(
    val id: String,
    val name: String,
    val artist: String,
    val album: String?,
    val cover: String?,
    val durationMs: Long,
)

data class NeteasePage(val songs: List<NeteaseSong>, val total: Int)

/**
 * 正文 + 译文 + 逐字（三条时间轴各自独立，交给上层自行对齐）。
 *
 * [yrc] 是网易云的逐字歌词：实测只有带 `yv=-1` 或走 `/api/song/lyric/v1` 时才返回，
 * 老接口 `/api/song/lyric` 不带这个参数就完全没有这个字段。
 */
data class NeteaseLyric(
    val lrc: String?,
    val translation: String?,
    val yrc: String?,
    /** 音译（romalrc）：老接口不返回，只有 v1 + yrv=-1 才有 */
    val roma: String? = null,
)

/**
 * 搜索在客户端完成：直接调网易云公开接口，**不经过解析服务、不需要密钥**。
 *
 * | 用途 | 接口 |
 * | --- | --- |
 * | 搜索 | `GET /api/search/get?s=&type=1&limit=&offset=` |
 * | 封面 | `GET /api/song/detail?ids=[...]`（搜索接口只给 picId，所以要批量补） |
 * | 歌词 | `GET /api/song/lyric?id=&lv=-1&kv=-1&tv=-1` |
 * | 联想 | `GET /api/search/suggest/web?s=` |
 *
 * 实测（本机 curl）：搜索 200 有结果、歌词 200、详情 200 带 picUrl。
 */
@Singleton
class NeteaseApi @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
) {

    suspend fun search(keyword: String, page: Int, pageSize: Int): NeteasePage {
        val offset = (page.coerceAtLeast(1) - 1) * pageSize
        val body = get(
            "/api/search/get?s=${encode(keyword)}&type=1&limit=$pageSize&offset=$offset",
        ) ?: throw SourceError(502, "网易云搜索返回的不是 JSON")
        val page1 = parseSearch(body)
        if (page1.songs.isEmpty()) return page1
        return page1.copy(songs = fillCovers(page1.songs))
    }

    suspend fun suggest(keyword: String): List<String> {
        val body = runCatching {
            get("/api/search/suggest/web?s=${encode(keyword)}")
        }.getOrNull() ?: return emptyList()
        return parseSuggest(body)
    }

    /**
     * 同时取正文与译文：网易云把译文放在 `tlyric`，以前只用了 `lrc`，译文白拿了。
     * 这里把两份都返回，由上层用 C 解析器分别解析再按时间对齐。
     */
    suspend fun lyric(songId: String): NeteaseLyric {
        val body = runCatching {
            // v1 + yv=-1：这是拿到逐字歌词的条件（实测 2026-11-29）
            get("/api/song/lyric/v1?id=${encode(songId)}&lv=-1&kv=-1&tv=-1&yv=-1&ytv=-1&yrv=-1")
        }.getOrNull() ?: return NeteaseLyric(null, null, null)

        if ((body["nolyric"] as? JsonPrimitive)?.contentOrNull == "true") {
            return NeteaseLyric(null, null, null)
        }
        val lrc = ((body["lrc"] as? JsonObject)?.get("lyric") as? JsonPrimitive)
            ?.contentOrNull?.takeIf { it.isNotBlank() }
        val translation = ((body["tlyric"] as? JsonObject)?.get("lyric") as? JsonPrimitive)
            ?.contentOrNull?.takeIf { it.isNotBlank() }
        val yrc = ((body["yrc"] as? JsonObject)?.get("lyric") as? JsonPrimitive)
            ?.contentOrNull?.takeIf { it.isNotBlank() }
        // 音译：日韩曲常见；中文曲一般是空串。拿不到就当没有，不影响正文
        val roma = ((body["romalrc"] as? JsonObject)?.get("lyric") as? JsonPrimitive)
            ?.contentOrNull?.takeIf { it.isNotBlank() }
        return NeteaseLyric(lrc, translation, yrc, roma)
    }

    // ------------------------------------------------------------ 内部

    /** 批量补封面（一页一次请求，不是每首一次） */
    private suspend fun fillCovers(songs: List<NeteaseSong>): List<NeteaseSong> {
        val missing = songs.filter { it.cover.isNullOrBlank() }
        if (missing.isEmpty()) return songs
        val ids = missing.take(50).joinToString(",") { it.id }
        val body = runCatching { get("/api/song/detail?ids=[$ids]") }.getOrNull() ?: return songs
        val covers = parseCovers(body)
        return songs.map { song ->
            if (song.cover.isNullOrBlank()) song.copy(cover = covers[song.id]) else song
        }
    }

    // ---------------------------------------------------------- 在线目录
    //
    // 这几个是 P1 新增的：发现页 / 歌单 / 专辑 / 歌手 / 榜单。
    // 全部只读、不需要密钥，和搜索一样是客户端直连公开接口。

    suspend fun playlistDetail(id: String): NeteasePlaylistDetail? {
        val body = get("/api/v6/playlist/detail?id=${encode(id)}") ?: return null
        return parsePlaylistDetail(body)
    }

    suspend fun personalizedPlaylists(limit: Int): List<NeteasePlaylistDetail> {
        val body = runCatching { get("/api/personalized/playlist?limit=$limit") }.getOrNull()
            ?: return emptyList()
        return parsePersonalizedPlaylists(body)
    }

    suspend fun toplists(): List<NeteaseChart> {
        val body = runCatching { get("/api/toplist/detail") }.getOrNull() ?: return emptyList()
        return parseToplists(body)
    }

    /**
     * 按 id 批量取歌曲详情。
     *
     * 内部按 [DETAIL_BATCH] 切片：实测一次 50 个 id 稳定返回 50 首，再多就要看运气。
     * 这是「歌单全量歌曲」那条 404 接口的替代路线。
     */
    suspend fun songsByIds(ids: List<String>): List<NeteaseSong> {
        if (ids.isEmpty()) return emptyList()
        val result = ArrayList<NeteaseSong>(ids.size)
        ids.chunked(DETAIL_BATCH).forEach { chunk ->
            val body = runCatching {
                get("/api/song/detail?ids=[${chunk.joinToString(",")}]")
            }.getOrNull() ?: return@forEach
            result += parseSongsByIds(body)
        }
        return result
    }

    suspend fun albumDetail(id: String): NeteaseAlbumDetail? {
        val body = get("/api/album/${encode(id)}") ?: return null
        return parseAlbumDetail(body)
    }

    suspend fun artistDetail(id: String): NeteaseArtistDetail? {
        val body = get("/api/v1/artist/${encode(id)}") ?: return null
        return parseArtistDetail(body)
    }

    suspend fun artistAlbums(id: String, limit: Int = 30): List<NeteaseAlbumMeta> {
        val body = runCatching {
            get("/api/artist/albums/${encode(id)}?limit=$limit&offset=0")
        }.getOrNull() ?: return emptyList()
        return parseArtistAlbums(body)
    }

    private suspend fun get(pathAndQuery: String): JsonObject? {
        val request = try {
            Request.Builder()
                .url(NETEASE_BASE + pathAndQuery)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://music.163.com/")
                .header("Accept", "application/json, text/plain, */*")
                .get()
                .build()
        } catch (e: IllegalArgumentException) {
            throw SourceError(400, "网易云请求地址非法")
        }
        val text = withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful && body.isBlank()) {
                        throw SourceError(response.code, "网易云接口 HTTP ${response.code}")
                    }
                    body
                }
            } catch (e: IOException) {
                throw SourceError(503, "连不上网易云：${e.message ?: "网络错误"}")
            }
        }
        return runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
    }

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private companion object {
        /** 一次批量查详情最多带多少个 id（实测 50 稳定） */
        const val DETAIL_BATCH = 50

        const val NETEASE_BASE = "https://music.163.com"
        val USER_AGENT: String = com.yieyu.core.domain.util.HttpDefaults.USER_AGENT
    }
}

// ---------------------------------------------------------------------------
// 纯函数解析（放文件级，方便单测直接喂 JSON，不需要网络）
// ---------------------------------------------------------------------------

internal fun parseSearch(body: JsonObject): NeteasePage {
    val result = body["result"] as? JsonObject ?: return NeteasePage(emptyList(), 0)
    val array = result["songs"] as? JsonArray ?: return NeteasePage(emptyList(), 0)
    val songs = array.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = (item["id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        val name = (item["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        val artists = (item["artists"] as? JsonArray)
            ?.mapNotNull { a -> ((a as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull }
            ?.filter { it.isNotBlank() }
            .orEmpty()
        val album = item["album"] as? JsonObject
        NeteaseSong(
            id = id,
            name = name,
            artist = artists.joinToString("/"),
            album = (album?.get("name") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
            cover = (album?.get("picUrl") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
            durationMs = (item["duration"] as? JsonPrimitive)?.longOrNull ?: 0L,
        )
    }
    val total = (result["songCount"] as? JsonPrimitive)?.intOrNull ?: songs.size
    return NeteasePage(songs, total)
}

internal fun parseCovers(body: JsonObject): Map<String, String> {
    val array = body["songs"] as? JsonArray ?: return emptyMap()
    val result = LinkedHashMap<String, String>()
    for (element in array) {
        val item = element as? JsonObject ?: continue
        val id = (item["id"] as? JsonPrimitive)?.contentOrNull ?: continue
        val picUrl = ((item["album"] as? JsonObject)?.get("picUrl") as? JsonPrimitive)?.contentOrNull
        if (!picUrl.isNullOrBlank()) result[id] = picUrl
    }
    return result
}

internal fun parseSuggest(body: JsonObject): List<String> {
    val result = body["result"] as? JsonObject ?: return emptyList()
    fun names(key: String): List<String> =
        (result[key] as? JsonArray)
            ?.mapNotNull { e -> ((e as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull }
            .orEmpty()
    return (names("songs") + names("artists") + names("albums"))
        .filter { it.isNotBlank() }
        .distinct()
        .take(8)
}

package com.yieyu.core.network.source

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient

/** 客户端搜到的一首歌（网易云公开接口的字段已归一） */
data class NeteaseSong(
    val id: String,
    val name: String,
    val artist: String,
    /** 歌手列表原样保留：artist 是 "/" 拼的展示串，歌手名本身带 "/" 时拆不回来 */
    val artists: List<String> = emptyList(),
    val album: String?,
    val cover: String?,
    val durationMs: Long,
    val albumId: String? = null,
    val artistId: String? = null,
    /** 专辑发行年份（album.publishTime）；接口没给为 null，不猜 */
    val releaseYear: Int? = null,
    /** 全部歌手引用（id+名）：歌手页派生合作/相似歌手用，搜索接口不给 id 时只有名 */
    val artistRefs: List<NeteaseArtistRef> = emptyList(),
    /** 版权/付费标记（fee 映射，见 parseSearch）；接口没给为空 */
    val tags: List<String> = emptyList(),
)

/** 歌手引用（id 可空：老接口/搜索结果只给名字） */
data class NeteaseArtistRef(val id: String?, val name: String)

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
 * | 热搜 | `GET /api/search/hot?type=1111`（匿名实测 200，2026-12-12） |
 *
 * 实测（本机 curl）：搜索 200 有结果、歌词 200、详情 200 带 picUrl。
 */
@Singleton
class NeteaseApi @Inject constructor(
    client: OkHttpClient,
    private val json: Json,
    accountStore: com.yieyu.core.network.account.PlatformAccountStore,
) {
    // 走 PlatformHttp：登录 cookie 按域名白名单注入、重定向逐跳重判，不跨域泄漏
    private val http = PlatformHttp(client, json, accountStore)

    suspend fun search(keyword: String, page: Int, pageSize: Int): NeteasePage {
        val kw = keyword.trim()
        if (kw.isEmpty()) throw SourceError(400, "搜索关键词是空的")
        val size = pageSize.coerceIn(1, 100)
        // page/pageSize 不钳制时 offset 会 Int 溢出成负数，服务端回的东西就没法看了
        val offset = ((page.coerceIn(1, 10_000) - 1).toLong() * size).coerceAtMost(Int.MAX_VALUE.toLong())
        val body = get(
            "/api/search/get?s=${encode(kw)}&type=1&limit=$size&offset=$offset",
        ) ?: throw SourceError(502, "网易云搜索返回的不是 JSON")
        val page1 = parseSearch(body)
        if (page1.songs.isEmpty()) return page1
        return page1.copy(songs = fillCovers(page1.songs))
    }

    /**
     * 真歌词搜索：type=1006 按歌词内容匹配（公开接口，匿名可用）。
     * 返回形态与普通搜索同构（result.songs），复用同一解析与补封面。
     * 接口若改版回空/非 JSON，如实回空页，上层会标该平台无结果，
     * 不拿普通搜索结果冒充歌词命中。
     */
    suspend fun searchLyrics(fragment: String, pageSize: Int): NeteasePage {
        val kw = fragment.trim()
        if (kw.isEmpty()) return NeteasePage(emptyList(), 0)
        val size = pageSize.coerceIn(1, 100)
        val body = get(
            "/api/search/get?s=${encode(kw)}&type=1006&limit=$size&offset=0",
        ) ?: return NeteasePage(emptyList(), 0)
        val page = parseSearch(body)
        if (page.songs.isEmpty()) return page
        return page.copy(songs = fillCovers(page.songs))
    }

    /**
     * 目录搜索（专辑 type=10 / 歌手 type=100 / 歌单 type=1000）：
     * 与歌曲搜索同一公开接口、同一匿名口径，2026-12-14 实测三类均 200
     * 有结果。失败抛 [SourceError]（与歌曲搜索一致，不返回假空页）。
     */
    suspend fun searchAlbums(
        keyword: String,
        page: Int,
        pageSize: Int,
    ): com.yieyu.core.domain.model.CatalogSearchPage<
        com.yieyu.core.domain.model.AlbumSummary,
        > {
        val (kw, size, offset) = searchWindow(keyword, page, pageSize)
        val body = get("/api/search/get?s=${encode(kw)}&type=10&limit=$size&offset=$offset")
            ?: throw SourceError(502, "网易云专辑搜索返回的不是 JSON")
        return parseAlbumSearch(body, page.coerceIn(1, 10_000), size)
    }

    suspend fun searchArtists(
        keyword: String,
        page: Int,
        pageSize: Int,
    ): com.yieyu.core.domain.model.CatalogSearchPage<
        com.yieyu.core.domain.model.ArtistSummary,
        > {
        val (kw, size, offset) = searchWindow(keyword, page, pageSize)
        val body = get("/api/search/get?s=${encode(kw)}&type=100&limit=$size&offset=$offset")
            ?: throw SourceError(502, "网易云歌手搜索返回的不是 JSON")
        return parseArtistSearch(body, page.coerceIn(1, 10_000), size)
    }

    suspend fun searchPlaylists(
        keyword: String,
        page: Int,
        pageSize: Int,
    ): com.yieyu.core.domain.model.CatalogSearchPage<
        com.yieyu.core.domain.model.OnlinePlaylist,
        > {
        val (kw, size, offset) = searchWindow(keyword, page, pageSize)
        val body = get("/api/search/get?s=${encode(kw)}&type=1000&limit=$size&offset=$offset")
            ?: throw SourceError(502, "网易云歌单搜索返回的不是 JSON")
        return parsePlaylistSearch(body, page.coerceIn(1, 10_000), size)
    }

    /** 搜索窗口钳制（与歌曲搜索同口径，防 offset 溢出）；空词直接失败 */
    private fun searchWindow(keyword: String, page: Int, pageSize: Int): Triple<String, Int, Long> {
        val kw = keyword.trim()
        if (kw.isEmpty()) throw SourceError(400, "搜索关键词是空的")
        val size = pageSize.coerceIn(1, 100)
        val offset = ((page.coerceIn(1, 10_000) - 1).toLong() * size)
            .coerceAtMost(Int.MAX_VALUE.toLong())
        return Triple(kw, size, offset)
    }

    suspend fun suggest(keyword: String): List<String> {
        if (keyword.isBlank()) return emptyList()
        val body = try {
            get("/api/search/suggest/web?s=${encode(keyword.trim())}")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        return parseSuggest(body)
    }

    /** 热搜词：公开接口匿名可得；失败返回空，界面如实不展示 */
    suspend fun hotKeywords(): List<String> {
        val body = try {
            get("/api/search/hot?type=1111")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        return parseHotKeywords(body)
    }

    /**
     * 同时取正文与译文：网易云把译文放在 `tlyric`，以前只用了 `lrc`，译文白拿了。
     * 这里把两份都返回，由上层用 C 解析器分别解析再按时间对齐。
     */
    suspend fun lyric(songId: String): NeteaseLyric {
        val body = try {
            // v1 + yv=-1：这是拿到逐字歌词的条件（实测 2026-11-29）
            get("/api/song/lyric/v1?id=${encode(songId)}&lv=-1&kv=-1&tv=-1&yv=-1&ytv=-1&yrv=-1")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return NeteaseLyric(null, null, null)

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
        // 分批补全（以前只补前 50 首，pageSize 更大时后面的封面永远是空的）；
        // id 逐个编码，服务端数据里的怪字符不能拼进 query 改语义。
        val covers = HashMap<String, String>()
        missing.chunked(DETAIL_BATCH).forEach { chunk ->
            val ids = chunk.joinToString(",") { encode(it.id) }
            val body = try {
                get("/api/song/detail?ids=[$ids]")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } ?: return@forEach
            covers.putAll(parseCovers(body))
        }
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
        val body = try {
            get("/api/personalized/playlist?limit=${limit.coerceIn(1, 100)}")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        return parsePersonalizedPlaylists(body)
    }

    suspend fun toplists(): List<NeteaseChart> {
        val body = try {
            get("/api/toplist/detail")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        return parseToplists(body)
    }

    /**
     * 按 id 批量取歌曲详情。
     *
     * 内部按 [DETAIL_BATCH] 切片：实测一次 50 个 id 稳定返回 50 首，再多就要看运气。
     * 这是「歌单全量歌曲」那条 404 接口的替代路线。
     */
    suspend fun songsByIds(ids: List<String>): List<NeteaseSong> {
        val wanted = ids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (wanted.isEmpty()) return emptyList()
        val byId = HashMap<String, NeteaseSong>()
        wanted.chunked(DETAIL_BATCH).forEach { chunk ->
            val body = try {
                get("/api/song/detail?ids=[${chunk.joinToString(",") { encode(it) }}]")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } ?: return@forEach
            parseSongsByIds(body).forEach { byId[it.id] = it }
        }
        // 按入参顺序返回：详情接口不保证顺序，调用方不该再自己排一遍
        return wanted.mapNotNull { byId[it] }
    }

    suspend fun albumDetail(id: String): NeteaseAlbumDetail? {
        // v1 接口实测更稳（老接口偶发 -462 验证墙）；曲目在顶层 songs，解析已兼容
        val body = get("/api/v1/album/${encode(id)}") ?: return null
        return parseAlbumDetail(body)
    }

    suspend fun artistDetail(id: String): NeteaseArtistDetail? {
        val body = get("/api/v1/artist/${encode(id)}") ?: return null
        return parseArtistDetail(body)
    }

    /**
     * 歌手百科分节（主要成就/代表作品…）。2026-12-12 实测
     * `/api/artist/introduction?id=` 匿名可达；拉失败返回空，
     * 百科是增益信息，不能让歌手页整页挂掉。
     */
    suspend fun artistIntroduction(id: String): List<NeteaseWikiSection> {
        val body = try {
            get("/api/artist/introduction?id=${encode(id)}")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        return parseArtistIntroduction(body)
    }

    suspend fun artistAlbums(id: String, limit: Int = 30): List<NeteaseAlbumMeta> {
        val body = try {
            get("/api/artist/albums/${encode(id)}?limit=${limit.coerceIn(1, 100)}&offset=0")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        return parseArtistAlbums(body)
    }

    private suspend fun get(pathAndQuery: String): JsonObject? {
        // HTTP 失败就是失败（PlatformHttp 抛 SourceError）：以前只要 body 非空就当成功解析，
        // 403/500 的错误页会被解析成「搜不到歌」，把真因藏起来。
        val text = http.getText(
            NETEASE_BASE + pathAndQuery,
            "网易云",
            headers = mapOf("Referer" to "https://music.163.com/"),
        )
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
        // 网易云业务码：HTTP 200 里也可能带 code=-460（风控）/404 等，
        // 不看它就会把「被风控」显示成「没有结果」。
        val code = (root["code"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        if (code != null && code != 200 && code != 0) {
            throw SourceError(if (code in 100..599) code else 502, "网易云接口返回 code=$code")
        }
        return root
    }

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private companion object {
        /** 一次批量查详情最多带多少个 id（实测 50 稳定） */
        const val DETAIL_BATCH = 50

        const val NETEASE_BASE = "https://music.163.com"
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
        val id = (item["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@mapNotNull null
        val name = (item["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        val artistItems = (item["artists"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }.orEmpty()
        val artists = artistItems
            .mapNotNull { a -> (a["name"] as? JsonPrimitive)?.contentOrNull }
            .filter { it.isNotBlank() }
        val album = item["album"] as? JsonObject
        NeteaseSong(
            id = id,
            name = name,
            artist = artists.joinToString("/"),
            artists = artists,
            album = (album?.get("name") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
            albumId = (album?.get("id") as? JsonPrimitive)?.contentOrNull
                ?.trim()?.takeIf { it.isNotBlank() && it != "0" },
            artistId = artistItems.firstOrNull()
                ?.let { (it["id"] as? JsonPrimitive)?.contentOrNull }
                ?.trim()?.takeIf { it.isNotBlank() && it != "0" },
            cover = (album?.get("picUrl") as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() }?.let { SourceProtocol.toHttps(it) },
            durationMs = ((item["duration"] as? JsonPrimitive)?.longOrNull ?: 0L).coerceAtLeast(0L),
            releaseYear = (album?.get("publishTime") as? JsonPrimitive)?.longOrNull
                ?.let { yearOfEpochMs(it) },
            // fee：1=VIP 曲、4=付费专辑、8=低音质免费高音质付费（平台口径）；
            // 只透传标记展示，能不能播由解析通道实测，不据此拦截
            tags = when ((item["fee"] as? JsonPrimitive)?.intOrNull) {
                1 -> listOf("VIP")
                4 -> listOf("付费专辑")
                8 -> listOf("VIP音质")
                else -> emptyList()
            },
        )
    }.distinctBy { it.id }
    val total = ((result["songCount"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0)
        .coerceAtLeast(songs.size)
    return NeteasePage(songs, total)
}

internal fun parseCovers(body: JsonObject): Map<String, String> {
    val array = body["songs"] as? JsonArray ?: return emptyMap()
    val result = LinkedHashMap<String, String>()
    for (element in array) {
        val item = element as? JsonObject ?: continue
        val id = (item["id"] as? JsonPrimitive)?.contentOrNull ?: continue
        // 老字段 album、新字段 al 都认（和 parseSongArray 同一套兼容）
        val album = item["album"] as? JsonObject ?: item["al"] as? JsonObject
        val picUrl = (album?.get("picUrl") as? JsonPrimitive)?.contentOrNull
        if (!picUrl.isNullOrBlank()) result[id] = SourceProtocol.toHttps(picUrl)
    }
    return result
}

internal fun parseHotKeywords(body: JsonObject): List<String> {
    val hots = (body["result"] as? JsonObject)?.get("hots") as? JsonArray
        ?: return emptyList()
    return hots
        .mapNotNull { e ->
            ((e as? JsonObject)?.get("first") as? JsonPrimitive)?.contentOrNull
        }
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .take(20)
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

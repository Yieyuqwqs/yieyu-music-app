package com.yieyu.core.network.source

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put

/**
 * QQ音乐：正式搜索匿名不可用（实测 2026-12-11：旧 soso 接口 500 空响应，
 * 新 musicu 接口返回成功但空结果），只有 smartbox 联想匿名可用。
 *
 * 未登录时是**降级搜索**：单曲只有 songmid/歌名/歌手名（约 4 条、无分页、
 * 无专辑/时长/封面——smartbox 不给 albummid，封面拼法成立也拼不出）。
 * UI 必须明示「降级搜索（信息不全）」，见 [MusicPlatform.capabilityNote]。
 *
 * 登录后（设置→平台账号）解锁全量搜索：musicu 接口把 musickey 放请求体
 * `comm.authst`（不是 cookie 头），字段齐全、可分页。musickey 只从加密
 * 存储读、只发往 u.y.qq.com，不进日志。
 * 歌词接口匿名可用，但必须带 Referer（缺失回 -1310）。
 */
@Singleton
class QqSearchProvider @Inject constructor(
    client: okhttp3.OkHttpClient,
    json: Json,
    private val accountStore: com.yieyu.core.network.account.PlatformAccountStore,
) : PlatformSearchProvider {

    private val http = PlatformHttp(client, json, accountStore)

    override val platform: MusicPlatform = MusicPlatform.QQ

    override suspend fun search(keyword: String, page: Int, pageSize: Int): PlatformSearchPage {
        val pageNo = page.coerceAtLeast(1)
        if (accountStore.account(platform).isLoggedIn) {
            val full = runCatching { musicuSearch(keyword, pageNo, pageSize) }
                .getOrElse { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    null
                }
            if (full != null) return full
            // 全量搜索失败只降级 smartbox，绝不标记过期：搜索不是探活，
            // 弱网/5xx/非 JSON 等瞬时失败与 musickey 真过期长得一模一样，
            // 持久标记会把 cookie 完好的登录态关死、直连连请求都不发
            // （原本能听变听不了）。真过期由直连 retcode=104009 如实报错。
            // 后续页如实空（smartbox 无分页，不能拿同一批冒充下一页）
            if (pageNo > 1) return PlatformSearchPage(emptyList(), 0)
        } else if (pageNo > 1) {
            // smartbox 无分页语义：第 2 页起如实返回空，避免无限加载同一批
            return PlatformSearchPage(emptyList(), 0)
        }
        val root = smartbox(keyword)
            ?: throw SourceError(502, "QQ音乐联想接口返回的不是 JSON")
        val songs = parseQqSmartboxSongs(root)
        return PlatformSearchPage(songs, total = 0, hasMore = false)
    }

    /** 登录态全量搜索；拿不到 musickey/接口拒绝时返回 null（调用方降级） */
    private suspend fun musicuSearch(
        keyword: String,
        page: Int,
        pageSize: Int,
    ): PlatformSearchPage? {
        val cookie = accountStore.cookieForPurpose(
            platform, com.yieyu.core.domain.repository.CredentialPurpose.SYNC_PLAYLISTS,
        ) ?: return null
        val musickey = com.yieyu.core.network.account.CookieHeaders
            .value(cookie, "qm_keyst")
            ?: com.yieyu.core.network.account.CookieHeaders.value(cookie, "qqmusic_key")
            ?: return null
        val uin = accountStore.extra(platform, "uin", com.yieyu.core.domain.repository.CredentialPurpose.SYNC_PLAYLISTS)
            ?: com.yieyu.core.network.account.CookieHeaders.value(cookie, "uin")
                ?.removePrefix("o")
            ?: return null
        val size = pageSize.coerceIn(1, 50)
        val body = kotlinx.serialization.json.buildJsonObject {
            put("comm", kotlinx.serialization.json.buildJsonObject {
                put("ct", 24)
                put("cv", 0)
                put("uin", uin)
                put("authst", musickey)
            })
            put("req_0", kotlinx.serialization.json.buildJsonObject {
                put("module", "music.search.SearchCgiService")
                put("method", "DoSearchForQQMusicDesktop")
                put("param", kotlinx.serialization.json.buildJsonObject {
                    put("num_per_page", size)
                    put("page_num", page)
                    put("query", keyword.trim())
                    put("search_type", 0)
                })
            })
        }.toString()
        val text = http.postText(
            "https://u.y.qq.com/cgi-bin/musicu.fcg",
            platform.label,
            body = body,
            headers = mapOf("Referer" to "https://y.qq.com/"),
        )
        val root = PlatformHttp.parseJsonObject(text, Json { ignoreUnknownKeys = true })
            ?: return null
        return parseQqMusicuSearch(root)
    }

    override suspend fun suggest(keyword: String): List<String> {
        val root = try {
            smartbox(keyword)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        return parseQqSmartboxSongs(root).map { it.name }.distinct().take(8)
    }

    override suspend fun lyric(song: Song): PlatformLyric? {
        val mid = song.id.trim()
        if (mid.isEmpty()) return null
        val root = try {
            http.getJsonObject(
                "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg" +
                    "?songmid=${PlatformHttp.encode(mid)}&format=json&nobase64=1",
                platform.label,
                headers = mapOf("Referer" to "https://y.qq.com/"),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return null
        return parseQqLyric(root)
    }

    private suspend fun smartbox(keyword: String): JsonObject? = http.getJsonObject(
        "https://c.y.qq.com/splcloud/fcgi-bin/smartbox_new.fcg" +
            "?key=${PlatformHttp.encode(keyword.trim())}&format=json",
        platform.label,
        headers = mapOf("Referer" to "https://y.qq.com/"),
    )
}

// ---------------------------------------------------------------------------
// 纯函数解析（单测直接喂实测样本）
// ---------------------------------------------------------------------------

internal fun parseQqSmartboxSongs(root: JsonObject): List<PlatformSong> {
    val data = root["data"] as? JsonObject ?: return emptyList()
    // smartbox 单曲不带歌手 mid，但 singer 分区有；名字完全一致才认，避免认错人
    val singerMids = ((data["singer"] as? JsonObject)?.get("itemlist") as? JsonArray)
        ?.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val singerName = item.str("name") ?: return@mapNotNull null
            val singerMid = item.str("mid") ?: return@mapNotNull null
            singerName to singerMid
        }?.toMap().orEmpty()
    val song = data["song"] as? JsonObject ?: return emptyList()
    val items = song["itemlist"] as? JsonArray ?: return emptyList()
    return items.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        // mid 是 songmid（解析要的形态，大小写敏感）；没有 mid 的条目播不了，直接丢
        val mid = item.str("mid") ?: return@mapNotNull null
        val name = item.str("name") ?: return@mapNotNull null
        PlatformSong(
            id = mid,
            name = name,
            artists = listOfNotNull(item.str("singer")),
            albumId = null,
            artistId = item.str("singer")?.let { singerMids[it] },
            // smartbox 单曲不给专辑/时长/封面，如实留空，不编造
            album = null,
            cover = null,
            durationMs = 0L,
        )
    }.distinctBy { it.id }
}

internal fun parseQqLyric(root: JsonObject): PlatformLyric? {
    val code = root.int("code") ?: root.int("retcode")
    if (code != null && code != 0) return null
    val lyric = PlatformLyric(
        lrc = root.str("lyric"),
        translation = root.str("trans"),
    )
    return lyric.takeUnless { it.isEmpty }
}

/**
 * musicu 全量搜索解析（登录态）。结构：
 * req_0.data.body.song.list[]（mid/name/singer[]/album/interval），
 * 总数在 req_0.data.meta.sum 或 body.song.totalnum。
 * 接口拒绝（code 非 0）返回 null，调用方降级 smartbox（不标记过期）。
 */
internal fun parseQqMusicuSearch(root: JsonObject): PlatformSearchPage? {
    if ((root.int("code") ?: 0) != 0) return null
    val req = root["req_0"] as? JsonObject ?: return null
    if ((req.int("code") ?: 0) != 0) return null
    val data = req["data"] as? JsonObject ?: return null
    val song = ((data["body"] as? JsonObject)?.get("song") as? JsonObject) ?: return null
    val list = song["list"] as? JsonArray ?: return null
    val songs = list.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val mid = item.str("mid") ?: return@mapNotNull null
        val name = item.str("name") ?: item.str("title") ?: return@mapNotNull null
        val singers = (item["singer"] as? JsonArray)?.mapNotNull { it as? JsonObject }
            .orEmpty()
        val album = item["album"] as? JsonObject
        val albumMid = album?.str("mid")
        PlatformSong(
            id = mid,
            name = name,
            artists = singers.mapNotNull { it.str("name") },
            album = album?.str("name"),
            albumId = albumMid,
            artistId = singers.firstOrNull()?.str("mid"),
            cover = albumMid?.let {
                "https://y.gtimg.cn/music/photo_new/T002R300x300M000$it.jpg"
            },
            durationMs = (item.long("interval") ?: 0L).coerceAtLeast(0L) * 1000L,
            // 评论 topid 要数字 songid；全量搜索给 id 就带上，省一次换算请求
            altId = item.str("id")?.takeIf { it != "0" },
        )
    }.distinctBy { it.id }
    val total = (data["meta"] as? JsonObject)?.int("sum")
        ?: song.int("totalnum")
        ?: 0
    return PlatformSearchPage(songs, total.coerceAtLeast(0))
}

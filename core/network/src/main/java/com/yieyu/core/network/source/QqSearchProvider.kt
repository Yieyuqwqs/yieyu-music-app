package com.yieyu.core.network.source

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.domain.util.asBit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put

/** QQ音乐：全量搜索走 musicu 桌面形态（坤音实证匿名同形：u6 主机、ct=19/cv=2151、
 * 登录字段匿名为空），登录态带 musickey 增强；全量拿不到结果才降级 smartbox 联想。 */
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
        // 全量搜索失败只降级 smartbox，绝不标记过期：搜索不是探活，
        // 弱网/5xx/非 JSON 等瞬时失败与 musickey 真过期长得一模一样。
        // 匿名也先打全量（坤音免登录搜全量同形），空结果才降级联想。
        runCatching { musicuSearch(keyword, pageNo, pageSize) }
            .getOrElse { e ->
                (e as? kotlinx.coroutines.CancellationException)
                    ?.let { throw it }
                null
            }?.takeIf { it.songs.isNotEmpty() }?.let { return it }
        // smartbox 无分页语义：第 2 页起如实返回空，避免无限加载同一批
        pageNo.takeIf { it > 1 }
            ?.let { return PlatformSearchPage(emptyList(), 0) }
        val root = smartbox(keyword)
            ?: throw SourceError(502, "QQ音乐联想接口返回的不是 JSON")
        val songs = parseQqSmartboxSongs(root)
        return PlatformSearchPage(songs, total = 0, hasMore = false)
    }

    /** 全量搜索（匿名同形，登录带 musickey 增强）；接口拒绝时返回 null（调用方降级） */
    private suspend fun musicuSearch(
        keyword: String,
        page: Int,
        pageSize: Int,
    ): PlatformSearchPage? {
        val cookie = accountStore.cookieForPurpose(
            platform, com.yieyu.core.domain.repository.CredentialPurpose.SYNC_PLAYLISTS,
        )
        val musickey = cookie?.let {
            com.yieyu.core.network.account.CookieHeaders
                .value(it, SensitiveStrings.qqQmKeystField)
                ?: com.yieyu.core.network.account.CookieHeaders
                    .value(it, SensitiveStrings.qqMusicKeyField)
        }
        val uin = accountStore.extra(platform, "uin")
            ?: cookie?.let {
                com.yieyu.core.network.account.CookieHeaders.value(it, "uin")
                    ?.removePrefix("o")
            }
            ?: "0"
        val size = pageSize.coerceIn(1, 50)
        val body = kotlinx.serialization.json.buildJsonObject {
            put("comm", kotlinx.serialization.json.buildJsonObject {
                // 坤音匿名实证形态：桌面端 ct/cv + 随机 guid，登录字段匿名为空串
                put("ct", 19)
                put("cv", 2151)
                put("guid", java.util.UUID.randomUUID().toString().replace("-", ""))
                put("patch", 118)
                put("psrf_access_token", "")
                put("psrf_qqaccess_token", "")
                put("psrf_qqopenid", "")
                put("psrf_qqunionid", "")
                put("tmeAppID", "qqmusic")
                put("tmeLoginType", listOf(0, 1)[(musickey != null).asBit()])
                put("uin", uin)
                musickey?.let { put(SensitiveStrings.authstField, it) }
            })
            put(SensitiveStrings.qqReq0Field, kotlinx.serialization.json.buildJsonObject {
                put("module", "music.search.SearchCgiService")
                put("method", "DoSearchForQQMusicDesktop")
                put("param", kotlinx.serialization.json.buildJsonObject {
                    put("grp", 1)
                    put("num_per_page", size)
                    put("page_num", page)
                    put("query", keyword.trim())
                    put("remoteplace", "txt.newclient.top")
                    put("search_type", 0)
                    put(
                        "searchid",
                        java.util.UUID.randomUUID().toString().replace("-", ""),
                    )
                })
            })
        }.toString()
        val text = http.postText(
            SensitiveStrings.u6YQqMusicu,
            platform.label,
            body = body,
            headers = mapOf("Referer" to SensitiveStrings.qqOrigin),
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
        val mid = song.id.trim().takeIf { it.isNotEmpty() } ?: return null
        val root = try {
            http.getJsonObject(
                SensitiveStrings.cYQqLyricFcgiQueryLyricNew +
                    "?songmid=${PlatformHttp.encode(mid)}&format=json&nobase64=1",
                platform.label,
                headers = mapOf("Referer" to SensitiveStrings.qqOrigin),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return null
        return parseQqLyric(root)
    }

    private suspend fun smartbox(keyword: String): JsonObject? = http.getJsonObject(
        SensitiveStrings.cYQqSplcloudFcgiSmartboxNew +
            "?key=${PlatformHttp.encode(keyword.trim())}&format=json",
        platform.label,
        headers = mapOf("Referer" to SensitiveStrings.qqOrigin),
    )
}

// 纯函数解析（单测直接喂实测样本）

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
    return PlatformLyric(
        lrc = root.str("lyric"),
        translation = root.str("trans"),
    ).takeIf { code == null || code == 0 }
        ?.takeUnless { it.isEmpty }
}

/** musicu 全量搜索解析（登录态）。 */
internal fun parseQqMusicuSearch(root: JsonObject): PlatformSearchPage? {
    val req = (root[SensitiveStrings.qqReq0Field] as? JsonObject)
        ?.takeIf { (root.int("code") ?: 0) == 0 } ?: return null
    val data = (req["data"] as? JsonObject)
        ?.takeIf { (req.int("code") ?: 0) == 0 } ?: return null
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
                "${SensitiveStrings.yGtimgMusicPhotoNewT002R300x300M000}$it.jpg"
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

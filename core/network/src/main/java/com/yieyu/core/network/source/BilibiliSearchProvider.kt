package com.yieyu.core.network.source

import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.util.SensitiveStrings
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** 哔哩哔哩：搜索元数据匿名可用（实测 2026-12-11），但有 UA 讲究——移动端 UA 回错误页，
 * 桌面 UA + Referer 才回 JSON，无需 Cookie。 */
@Singleton
class BilibiliSearchProvider @Inject constructor(
    client: okhttp3.OkHttpClient,
    json: Json,
    accountStore: com.yieyu.core.network.account.PlatformAccountStore,
) : PlatformSearchProvider {

    private val http = PlatformHttp(client, json, accountStore)

    override val platform: MusicPlatform = MusicPlatform.BILIBILI

    override suspend fun search(keyword: String, page: Int, pageSize: Int): PlatformSearchPage {
        val url = SensitiveStrings.bilibiliWebInterfaceSearchType +
            "?search_type=video&keyword=${PlatformHttp.encode(keyword.trim())}" +
            "&page=${page.coerceAtLeast(1)}"
        val root = http.getJsonObject(url, platform.label, headers = HEADERS)
            ?: throw SourceError(502, "哔哩哔哩搜索返回的不是 JSON")
        root.int("code")?.takeIf { it != 0 }?.let { code ->
            throw SourceError(
                code.takeIf { it in 100..599 } ?: 502,
                "哔哩哔哩搜索被拒（code=$code）",
            )
        }
        val result = parseBilibiliSearch(root)
        // 接口固定每页 20 条；调用方 pageSize 更小时截断，避免分页错位
        return result.copy(songs = result.songs.take(pageSize.coerceIn(1, 100)))
    }

    override suspend fun suggest(keyword: String): List<String> {
        val root = try {
            http.getJsonObject(
                "${SensitiveStrings.searchBilibiliMainSuggest}?term=${PlatformHttp.encode(keyword.trim())}",
                platform.label,
                headers = HEADERS,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        return parseBilibiliSuggest(root)
    }

    private companion object {
        val HEADERS = mapOf(
            // 移动端 UA 实测回错误页；桌面 UA 才回 JSON
            "User-Agent" to
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
            "Referer" to SensitiveStrings.searchBilibili,
        )
    }
}

// 纯函数解析（单测直接喂实测样本）

internal fun parseBilibiliSearch(root: JsonObject): PlatformSearchPage {
    val data = root["data"] as? JsonObject ?: return PlatformSearchPage(emptyList(), 0)
    val result = data["result"] as? JsonArray ?: return PlatformSearchPage(emptyList(), 0)
    val songs = result.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val bvid = item.str("bvid") ?: return@mapNotNull null
        val title = item.str("title")?.let { stripHtmlTags(it) }
            ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        PlatformSong(
            id = bvid,
            name = title,
            artists = listOfNotNull(item.str("author")),
            album = null,
            albumId = null,
            // mid 是 UP 主 id，歌手页降级按 UP 主名搜其视频
            artistId = item.str("mid")?.takeIf { it != "0" },
            cover = item.str("pic")?.let { pic ->
                when {
                    pic.startsWith("//") -> "https:$pic"
                    pic.startsWith("http://") -> SourceProtocol.toHttps(pic)
                    else -> pic
                }
            },
            durationMs = parseBilibiliDurationMs(item.str("duration")),
            // 评论接口要 oid=aid，搜索结果里就有；不带走就再也拿不回来
            // （view 接口匿名实测 412），所以在这里存进 altId 随歌走
            altId = item.str("aid")?.takeIf { it != "0" },
        )
    }.distinctBy { it.id }
    val total = (data.int("numResults") ?: 0).coerceAtLeast(0)
    return PlatformSearchPage(songs, total)
}

internal fun parseBilibiliSuggest(root: JsonObject): List<String> {
    val tags = ((root["result"] as? JsonObject)?.get("tag") as? JsonArray)
        ?: return emptyList()
    return tags.mapNotNull { element -> (element as? JsonObject)?.str("value") }
        .filter { it.isNotBlank() }.distinct().take(8)
}

/** 标题里的 <em class="keyword"> 高亮标签剥掉，实体还原 */
internal fun stripHtmlTags(raw: String): String = removeTagSpans(raw)
    .replace("&amp;", "&")
    .replace("&quot;", "\"")
    .replace("&#39;", "'")
    .replace("&lt;", "<")
    .replace("&gt;", ">")
    .trim()

/** 剥 <…> 标签段：< 后至少一字非 > 再到 >；不成段的 < 原样保留 */
private fun removeTagSpans(raw: String): String =
    com.yieyu.core.domain.util.TextScan.splice(raw) { index ->
        val close = raw.indexOf('>', index + 1)
        (close + 1 to "").takeIf { raw[index] == '<' && close > index + 1 }
    }

/** "4:30" / "1:02:03" → 毫秒；解析不了回 0 */
internal fun parseBilibiliDurationMs(raw: String?): Long {
    val text = raw?.takeIf { it.isNotBlank() } ?: return 0L
    val parts = text.trim().split(":").map { it.toLongOrNull() ?: return 0L }
    val seconds = when (parts.size) {
        2 -> parts[0] * 60 + parts[1]
        3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
        else -> return 0L
    }
    return seconds.coerceAtLeast(0L) * 1000L
}

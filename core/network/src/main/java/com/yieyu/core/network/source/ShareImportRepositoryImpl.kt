package com.yieyu.core.network.source

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.ImportedPlaylist
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.PlaylistImportException
import com.yieyu.core.domain.repository.ShareImportRepository
import com.yieyu.core.domain.util.ShareImportLinkParser
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient

/**
 * 番茄分享单曲导入：只读公开分享页的曲目元数据。
 *
 * 2026-12-12 本机公开实测（两条真实分享短链，App 同款 UA）：
 * - `GET m.novelfm.com/s/<短码>/` → 302 到
 *   `m.changdunovel.com/ug-ssr/pages/music-share?book_id=…&share_id=…&…`，
 *   SSR HTML 约 84–94KB，HTTP 200，无滑块/登录墙；
 * - 元数据在 `window._ROUTER_DATA` 的
 *   `loaderData.music-share_page.pageData.api_book_info`：
 *   name（歌名）/ author（歌手）/ book_id /
 *   common_book_info.album_title（专辑）/ audio_thumb_uri（封面）；
 * - og:title=歌名、og:description=歌手、og:image=封面，可作兜底；
 * - **没有时长**（导入曲目 durationMs=0，换源匹配按「未校验时长」降级标注）；
 * - 只带 book_id（或 book_id+share_id）打开落地页拿不到数据，
 *   必须原样跟分享链接的重定向——所以这里不裁剪链接参数，
 *   但链接里的分享者标识不落盘、不外发，只用于这一次拉页；
 * - 页面里还有 video_info 播放地址：**不取不用**，播放走跨平台
 *   同曲匹配（见 UrlResolver 换源），不绕番茄的播放链路。
 *
 * 歌单分享没有公开样本可测：链接若落到非 music-share 页或页里
 * 没有 api_book_info，明确报错，不拿推荐列表冒充歌单。
 *
 * 性能：拉页在 PlatformHttp 的 IO 调度器上挂起等待；HTML 解析
 * （约 90KB 的 JSON+正则）放 Default 调度器，不占主线程帧时间。
 */
@Singleton
class ShareImportRepositoryImpl @Inject constructor(
    client: OkHttpClient,
    private val json: Json,
) : ShareImportRepository {

    // 不传 accountStore：分享页是公开页，任何平台的登录 cookie 都不该带过去
    private val http = PlatformHttp(client, json, accountStore = null)

    override suspend fun fetchFanqieSong(
        url: String,
        textTitle: String?,
        textArtist: String?,
    ): ImportedPlaylist {
        val host = runCatching { java.net.URI(url).host }.getOrNull()
        if (!ShareImportLinkParser.isFanqieHost(host)) {
            throw PlaylistImportException("这不是番茄分享链接（只认 novelfm.com / changdunovel.com）")
        }
        val html = try {
            http.getText(url, "番茄音乐")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 页面拉不到但分享文案里有歌名/歌手：用文案元数据导入，
            // 并如实标注来源；文案也没有就把失败原因原样给用户
            return textFallback(textTitle, textArtist, url)
                ?: throw PlaylistImportException(
                    "拉取番茄分享页失败：${e.message ?: "网络错误"}。" +
                        "可以把完整分享文案（带【音乐《歌名》—歌手】）一起粘贴再试",
                )
        }
        val song = withContext(Dispatchers.Default) {
            FanqieSharePageParser.parse(html, json)
        } ?: return textFallback(textTitle, textArtist, url)
            ?: throw PlaylistImportException(
                "这个番茄链接的页面里没有曲目信息（可能是歌单/活动分享，" +
                    "或链接已失效）。目前只支持番茄单曲分享导入",
            )
        return ImportedPlaylist(
            platform = MusicPlatform.FANQIE,
            playlistId = song.id,
            name = song.title,
            coverUrl = song.coverUrl,
            declaredTrackCount = 1,
            songs = listOf(song),
            isSingleSong = true,
            note = "番茄分享页解析。番茄无直连播放，点播时自动匹配其他平台同曲音源并标注实际来源",
        )
    }

    /**
     * 分享文案兜底：歌名/歌手来自用户粘贴的原文。
     * id 用短链短码（同一链接重复导入判重一致），没有短码用歌名+歌手拼。
     */
    private fun textFallback(
        textTitle: String?,
        textArtist: String?,
        url: String,
    ): ImportedPlaylist? {
        val title = textTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val artist = textArtist?.trim().orEmpty()
        val code = Regex("""/s/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
        val song = Song(
            id = code?.let { "share:$it" } ?: "share:$title|$artist",
            title = title,
            artist = artist,
            source = MusicPlatform.FANQIE,
        )
        return ImportedPlaylist(
            platform = MusicPlatform.FANQIE,
            playlistId = song.id,
            name = title,
            declaredTrackCount = 1,
            songs = listOf(song),
            isSingleSong = true,
            note = "分享页没拉到，歌名/歌手来自分享文案。点播时自动匹配其他平台同曲音源并标注实际来源",
        )
    }
}

/**
 * 番茄 music-share SSR 页解析（纯函数，单测覆盖）。
 * 优先 _ROUTER_DATA 的 api_book_info（字段全），og meta 兜底；
 * 两处都拿不到歌名就返回 null，不造数据。
 */
internal object FanqieSharePageParser {

    private const val ROUTER_MARKER = "window._ROUTER_DATA = "

    fun parse(html: String, json: Json): Song? {
        parseRouterData(html, json)?.let { return it }
        return parseOgMeta(html)
    }

    private fun parseRouterData(html: String, json: Json): Song? {
        val start = html.indexOf(ROUTER_MARKER)
        if (start < 0) return null
        val jsonStart = start + ROUTER_MARKER.length
        val jsonEnd = html.indexOf("</script>", jsonStart)
        if (jsonEnd <= jsonStart) return null
        val root = runCatching {
            json.parseToJsonElement(html.substring(jsonStart, jsonEnd).trim().trimEnd(';'))
        }.getOrNull() as? JsonObject ?: return null
        val info = (((root["loaderData"] as? JsonObject)
            ?.get("music-share_page") as? JsonObject)
            ?.get("pageData") as? JsonObject)
            ?.get("api_book_info") as? JsonObject ?: return null
        val title = info.str("name") ?: info.str("book_name") ?: return null
        val bookId = info.str("book_id") ?: info.str("id") ?: return null
        val album = (info["common_book_info"] as? JsonObject)?.str("album_title")
        return Song(
            id = bookId,
            title = title,
            artist = info.str("author").orEmpty(),
            album = album,
            coverUrl = info.str("audio_thumb_uri") ?: info.str("audio_thumb_uri_webp"),
            durationMs = 0L,
            source = MusicPlatform.FANQIE,
        )
    }

    private fun parseOgMeta(html: String): Song? {
        val title = ogContent(html, "og:title") ?: return null
        // og 兜底拿不到 book_id，用歌名+歌手作 id（判重一致即可）
        val artist = ogContent(html, "og:description").orEmpty()
        return Song(
            id = "share:$title|$artist",
            title = title,
            artist = artist,
            coverUrl = ogContent(html, "og:image"),
            durationMs = 0L,
            source = MusicPlatform.FANQIE,
        )
    }

    /** <meta ... name="og:title" content="...">，属性顺序两种都认 */
    private fun ogContent(html: String, property: String): String? {
        val patterns = listOf(
            Regex(
                """<meta[^>]*name=["']${Regex.escape(property)}["'][^>]*content=["']([^"']*)["']""",
            ),
            Regex(
                """<meta[^>]*content=["']([^"']*)["'][^>]*name=["']${Regex.escape(property)}["']""",
            ),
        )
        for (pattern in patterns) {
            val value = pattern.find(html)?.groupValues?.get(1)
                ?.let { unescapeHtml(it) }?.trim()?.takeIf { it.isNotEmpty() }
            if (value != null) return value
        }
        return null
    }

    private fun unescapeHtml(text: String): String = text
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
}

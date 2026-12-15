package com.yieyu.core.network.source

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.ImportedPlaylist
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.PlaylistImportException
import com.yieyu.core.domain.repository.ShareImportRepository
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.domain.util.ShareImportLinkParser
import com.yieyu.core.domain.util.TextScan
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient

/** 番茄分享单曲导入：只读公开分享页的曲目元数据。 */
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
        runCatching { java.net.URI(url).host }.getOrNull()
            .takeIf { ShareImportLinkParser.isFanqieHost(it) }
            ?: throw PlaylistImportException(
                "这不是番茄分享链接（只认 ${SensitiveStrings.fanqieNovelHostSuffix} / " +
                    "${SensitiveStrings.fanqieChangduHostSuffix}）",
            )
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

    /** 分享文案兜底：歌名/歌手来自用户粘贴的原文。id 用短链短码（同一链接重复导入判重一致），
     * 没有短码用歌名+歌手拼。 */
    private fun textFallback(
        textTitle: String?,
        textArtist: String?,
        url: String,
    ): ImportedPlaylist? {
        val title = textTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val artist = textArtist?.trim().orEmpty()
        val code = shareShortCode(url)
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

/** 番茄 music-share SSR 页解析（纯函数，单测覆盖）。优先 _ROUTER_DATA 的 api
 * _book_info（字段全），og meta 兜底；两处都拿不到歌名就返回 null，不造数据。 */
internal object FanqieSharePageParser {

    private const val ROUTER_MARKER = "window._ROUTER_DATA = "

    fun parse(html: String, json: Json): Song? {
        parseRouterData(html, json)?.let { return it }
        return parseOgMeta(html)
    }

    private fun parseRouterData(html: String, json: Json): Song? {
        val jsonStart = html.indexOf(ROUTER_MARKER)
            .takeIf { it >= 0 }?.plus(ROUTER_MARKER.length) ?: return null
        val jsonEnd = html.indexOf("</script>", jsonStart)
            .takeIf { it > jsonStart } ?: return null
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
    private fun ogContent(html: String, property: String): String? =
        listOf(true, false).firstNotNullOfOrNull { nameFirst ->
            metaContent(html, property, nameFirst)
                ?.let { unescapeHtml(it) }?.trim()?.takeIf { it.isNotEmpty() }
        }

    /**
     * 一种属性顺序的 meta 扫描：<meta 后同标签内（不跨 >）先出现
     * name/content 之一、再出现另一个，content 值不含引号。
     * 同标签内有多个候选属性时取最靠后能成立的组合（原贪婪回退口径），
     * 逐个 <meta 试。
     */
    private fun metaContent(html: String, property: String, nameFirst: Boolean): String? =
        TextScan.occurrences(html, "<meta").firstNotNullOfOrNull { at ->
            metaContentAt(html, at + "<meta".length, property, nameFirst)
        }

    private fun metaContentAt(
        html: String,
        start: Int,
        property: String,
        nameFirst: Boolean,
    ): String? {
        val (first, second) = listOfNotNull(
            ("name" to "content").takeIf { nameFirst },
            "content" to "name",
        ).first()
        // 第一段 [^>]* 贪婪：第一个属性的出现位置从最靠后往前试
        return attrOccurrencesDescending(html, start, first)
            .firstNotNullOfOrNull { firstAt ->
                attrValueAt(html, firstAt, first)?.let { firstValue ->
                    metaSecondAttr(
                        html, firstValue.second, property, nameFirst, second,
                        firstValue.first,
                    )
                }
            }
    }

    private fun metaSecondAttr(
        html: String,
        start: Int,
        property: String,
        nameFirst: Boolean,
        second: String,
        firstValue: String,
    ): String? =
        attrOccurrencesDescending(html, start, second)
            .firstNotNullOfOrNull { secondAt ->
                attrValueAt(html, secondAt, second)?.let { secondValue ->
                    val (nameValue, contentValue) = listOfNotNull(
                        (firstValue to secondValue.first)
                            .takeIf { nameFirst },
                        secondValue.first to firstValue,
                    ).first()
                    contentValue.takeIf { nameValue == property }
                }
            }

    /**
     * [start] 起同标签内（不跨 >）的 `属性=` 出现下标序列，从最靠后往前。
     * 属性名作为子串出现即算（与原口径一致，不查词边界）。
     */
    private fun attrOccurrencesDescending(
        html: String,
        start: Int,
        attr: String,
    ): Sequence<Int> {
        val marker = "$attr="
        val tagEnd = html.indexOf('>', start).takeIf { it >= 0 } ?: html.length
        return generateSequence(
            html.lastIndexOf(marker, tagEnd - marker.length),
        ) { previous -> html.lastIndexOf(marker, previous - 1) }
            .takeWhile { it >= start }
    }

    /** [attrAt] 处 `属性="值"`/`属性='值'`：返回 (值, 值后下标)，形态不成立 null */
    private fun attrValueAt(html: String, attrAt: Int, attr: String): Pair<String, Int>? {
        val quoteAt = attrAt + attr.length + 1
        val valueStart = quoteAt + 1
        val valueEnd = TextScan.runEnd(html, valueStart) { it != '"' && it != '\'' }
        val valid = quoteAt < html.length && html[quoteAt] in "\"'" &&
            valueEnd < html.length
        return (html.substring(
            minOf(valueStart, html.length), minOf(valueEnd, html.length),
        ) to valueEnd + 1).takeIf { valid }
    }

    private fun unescapeHtml(text: String): String = text
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
}

/** 短链 /s/短码 的短码段（字母数字下划线连字符），逐处标记试 */
private fun shareShortCode(url: String): String? =
    TextScan.occurrences(url, "/s/").firstNotNullOfOrNull { at ->
        val start = at + 3
        val end = TextScan.runEnd(url, start) {
            TextScan.isAlnum(it) || it == '_' || it == '-'
        }
        url.substring(start, end).takeIf { end > start }
    }

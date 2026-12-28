package com.yieyu.core.network.source

import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.domain.util.asBit

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.util.TextScan
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonObject

/** 酷我：公开搜索接口 `search.kuwo.cn/r.s`（https，
 * 匿名实测 2026-12-11 可用）。 */
@Singleton
class KuwoSearchProvider @Inject constructor(
    client: okhttp3.OkHttpClient,
    json: Json,
    accountStore: com.yieyu.core.network.account.PlatformAccountStore,
) : PlatformSearchProvider {

    private val http = PlatformHttp(client, json, accountStore)
    private val jsonParser = json

    override val platform: MusicPlatform = MusicPlatform.KUWO

    override suspend fun search(keyword: String, page: Int, pageSize: Int): PlatformSearchPage {
        val size = pageSize.coerceIn(1, 100)
        val pn = (page.coerceAtLeast(1) - 1).coerceAtMost(10_000)
        val url = "${SensitiveStrings.searchKuwoR}?all=${PlatformHttp.encode(keyword.trim())}" +
            "&ft=music&itemset=web_2013&client=kt&pn=$pn&rn=$size&rformat=json&encoding=utf8"
        val text = http.getText(url, platform.label)
        return parseKuwoSearch(text)
    }

    /** 酷我没有可用的匿名联想接口（searchKey 实测回 illegal），用小页搜索的歌名作联想 */
    override suspend fun suggest(keyword: String): List<String> = try {
        search(keyword, page = 1, pageSize = 8).songs.map { it.name }.distinct().take(8)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    }

    override suspend fun lyric(song: Song): PlatformLyric? {
        val id = song.id.trim().removePrefix("MUSIC_").takeIf { it.isNotEmpty() } ?: return null
        val text = try {
            http.getText(
                "${SensitiveStrings.kuwoNewh5SinglesSonginfoandlrc}?musicId=${PlatformHttp.encode(id)}&httpsStatus=1",
                platform.label,
                headers = mapOf("Referer" to SensitiveStrings.kuwoOrigin),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        val root = PlatformHttp.parseJsonObject(text, jsonParser) ?: return null
        val lrc = parseKuwoLyric(root) ?: return null
        return PlatformLyric(lrc = lrc)
    }
}

// 纯函数解析（单测直接喂实测样本）

internal fun parseKuwoSearch(text: String): PlatformSearchPage {
    val total = kuwoTotal(text)?.toIntOrNull() ?: 0
    // 按 MUSICRID 切段逐首提取字段：伪 JSON 里有嵌套对象，整份转 JSON 不可靠
    val matches = kuwoMusicRids(text)
    // 每条记录以 {'AARTIST': 开头，用它切段，避免字段串到下一首
    val itemStarts = literalOccurrences(text, "{'AARTIST':")
    val songs = matches.mapNotNull { match ->
        val start = itemStarts.lastOrNull { it <= match.first } ?: match.first
        val end = itemStarts.firstOrNull { it > match.first } ?: text.length
        val segment = text.substring(start, end)
        fun field(name: String): String? =
            kuwoField(segment, name)
                ?.let { cleanKuwoText(it) }?.takeIf { it.isNotBlank() }
        val name = field("SONGNAME") ?: field("NAME") ?: return@mapNotNull null
        val artist = field("ARTIST")
        val albumPic = field("web_albumpic_short")
        val artistPic = field("web_artistpic_short")
        PlatformSong(
            id = match.second,
            name = name,
            artists = listOfNotNull(artist),
            album = field("ALBUM"),
            // 实测 ALBUMID 常为 0、ARTISTID 有值；0 表示没有，如实留空
            albumId = field("ALBUMID")?.takeIf { it != "0" },
            artistId = field("ARTISTID")?.takeIf { it != "0" },
            cover = when {
                !albumPic.isNullOrBlank() ->
                    // 首段尺寸升到 300 取大图（实测 300 可用、500 是 404）
                    SensitiveStrings.img1KuwoStarAlbumcover +
                        ("300/" + albumPic.drop(4))
                            .takeIf { albumPic.startsWith("120/") } ?: albumPic
                !artistPic.isNullOrBlank() -> "${SensitiveStrings.img1KuwoStarStarheads}$artistPic"
                else -> null
            },
            durationMs = (field("DURATION")?.toLongOrNull() ?: 0L).coerceAtLeast(0L) * 1000L,
        )
    }.distinctBy { it.id }
    return PlatformSearchPage(songs, total.coerceAtLeast(0))
}

/** 'TOTAL':'123' / 'TOTAL':123 的数字原文，逐处标记试 */
private fun kuwoTotal(text: String): String? =
    TextScan.occurrences(text, "'TOTAL':").firstNotNullOfOrNull { at ->
        var start = at + "'TOTAL':".length
        start += (start < text.length && text[start] == '\'').asBit()
        val end = TextScan.runEnd(text, start, TextScan::isDigit)
        text.substring(start, end).takeIf { end > start }
    }

/** 'MUSICRID':'MUSIC_123' 各处：(出现下标, id) */
private fun kuwoMusicRids(text: String): List<Pair<Int, String>> {
    val marker = "'MUSICRID':'MUSIC_"
    return TextScan.collect(text) { index ->
        val start = index + marker.length
        val end = TextScan.runEnd(text, start, TextScan::isDigit)
        val valid = text.startsWith(marker, index) && end > start &&
            end < text.length && text[end] == '\''
        (end + 1 to text.substring(
            minOf(start, text.length), minOf(end, text.length),
        ))
            .takeIf { valid }
    }
}

/** 字面串的全部出现下标（不重叠） */
private fun literalOccurrences(text: String, literal: String): List<Int> =
    TextScan.collect(text) { index ->
        (index + literal.length to index).takeIf {
            text.startsWith(literal, index)
        }
    }.map { it.first }

/** '字段名':'值' 的值（值不含单引号），逐处标记试 */
private fun kuwoField(segment: String, name: String): String? =
    TextScan.occurrences(segment, "'$name':'").firstNotNullOfOrNull { at ->
        val start = at + name.length + 4
        val close = segment.indexOf('\'', start)
        segment.substring(start, maxOf(close, start)).takeIf { close >= 0 }
    }

internal fun cleanKuwoText(raw: String): String = raw
    .replace("&nbsp;", " ")
    .replace("\\u0026", "&")
    .replace("&amp;", "&")
    .replace("&quot;", "\"")
    .replace("&#39;", "'")
    .trim()

/** lrclist（[{time:"29.26", lineLyric:"..."}]）→ LRC 文本 */
internal fun parseKuwoLyric(root: JsonObject): String? {
    val data = root["data"] as? JsonObject ?: return null
    val list = data["lrclist"] as? JsonArray ?: return null
    val lines = list.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val seconds = item.str("time")?.toDoubleOrNull() ?: return@mapNotNull null
        val text = item.str("lineLyric")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        // 29.26 * 1000 在浮点下是 29259.999…，截断会把厘秒写成 .25，必须四舍五入
        val totalMs = (seconds * 1000).roundToLong().coerceAtLeast(0L)
        val mm = totalMs / 60_000
        val ss = (totalMs % 60_000) / 1000
        val cs = (totalMs % 1000) / 10
        "[%02d:%02d.%02d]%s".format(mm, ss, cs, text.trim())
    }
    return lines.takeIf { it.isNotEmpty() }?.joinToString("\n")
}

package com.yieyu.core.network.source

import com.yieyu.core.domain.lyric.WordLyricFormat
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.util.SensitiveStrings
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** 酷狗：公开搜索接口 `mobilecdn.kugou.com/api/v3/search/song`。 */
@Singleton
class KugouSearchProvider @Inject constructor(
    client: okhttp3.OkHttpClient,
    json: Json,
    accountStore: com.yieyu.core.network.account.PlatformAccountStore,
) : PlatformSearchProvider {

    private val http = PlatformHttp(client, json, accountStore)

    override val platform: MusicPlatform = MusicPlatform.KUGOU

    override suspend fun search(keyword: String, page: Int, pageSize: Int): PlatformSearchPage {
        val size = pageSize.coerceIn(1, 100)
        val url = "${SensitiveStrings.mobilecdnKugouSearchSong}?format=json" +
            "&keyword=${PlatformHttp.encode(keyword.trim())}" +
            "&page=${page.coerceAtLeast(1)}&pagesize=$size&showtype=1"
        val root = http.getJsonObject(url, platform.label)
            ?: throw SourceError(502, "酷狗搜索返回的不是 JSON")
        return parseKugouSearch(root)
    }

    override suspend fun suggest(keyword: String): List<String> {
        val root = try {
            http.getJsonObject(
                "${SensitiveStrings.searchtipKugouGetSearchTip}?keyword=${PlatformHttp.encode(keyword.trim())}",
                platform.label,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        return parseKugouSuggest(root)
    }

    override suspend fun lyric(song: Song): PlatformLyric? {
        val hash = song.id.trim().lowercase().takeIf { it.isNotEmpty() } ?: return null
        return try {
            val keyword = listOf(song.artist, song.title)
                .filter { it.isNotBlank() }.joinToString(" - ")
            val searchUrl = "${SensitiveStrings.krcsKugouSearch}?ver=1&man=yes&client=mobi" +
                "&keyword=${PlatformHttp.encode(keyword)}" +
                "&duration=${song.durationMs.coerceAtLeast(0L)}&hash=${PlatformHttp.encode(hash)}"
            val searchRoot = http.getJsonObject(searchUrl, platform.label) ?: return null
            val candidate = parseKugouLyricCandidate(searchRoot) ?: return null
            // fmt=krc 拿逐字（实测 2026-12-14《山丘》91 行逐字）；解不出再退 fmt=lrc 行级
            val base = "${SensitiveStrings.krcsKugouDownload}?ver=1&client=pc" +
                "&id=${PlatformHttp.encode(candidate.first)}" +
                "&accesskey=${PlatformHttp.encode(candidate.second)}&charset=utf8"
            val krcRoot = http.getJsonObject("$base&fmt=krc", platform.label)
            val krc = krcRoot?.let { decodeKugouKrc(it) }
            when {
                krc != null -> PlatformLyric(
                    word = krc,
                    wordFormat = WordLyricFormat.KRC,
                )
                else -> {
                    val lrcRoot = http.getJsonObject("$base&fmt=lrc", platform.label)
                        ?: return null
                    PlatformLyric(lrc = parseKugouLyricContent(lrcRoot) ?: return null)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }
}

// 纯函数解析（单测直接喂实测样本）

internal fun parseKugouSearch(root: JsonObject): PlatformSearchPage {
    val data = root["data"] as? JsonObject ?: return PlatformSearchPage(emptyList(), 0)
    val info = data["info"] as? JsonArray ?: return PlatformSearchPage(emptyList(), 0)
    val songs = info.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val hash = item.str("hash")?.lowercase() ?: return@mapNotNull null
        val name = item.str("songname") ?: item.str("songname_original")
            ?: return@mapNotNull null
        val singer = item.str("singername")
        val coverTemplate = ((item["trans_param"] as? JsonObject)?.str("union_cover"))
        PlatformSong(
            id = hash,
            name = name,
            artists = singer?.split("、", "&", "/")
                ?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
            album = item.str("album_name"),
            albumId = item.str("album_id")?.takeIf { it != "0" },
            // 搜索结果不给 singer id，歌手入口降级按歌手名搜
            artistId = null,
            cover = coverTemplate
                ?.replace("{size}", "480")
                ?.let { SourceProtocol.toHttps(it) },
            durationMs = (item.long("duration") ?: 0L).coerceAtLeast(0L) * 1000L,
            // 评论等附属接口认 album_audio_id，不是 hash；先随歌保存
            altId = item.str(SensitiveStrings.kugouAlbumAudioIdField)?.takeIf { it != "0" },
        )
    }.distinctBy { it.id }
    val total = (data.int("total") ?: 0).coerceAtLeast(0)
    return PlatformSearchPage(songs, total)
}

internal fun parseKugouSuggest(root: JsonObject): List<String> {
    val data = root["data"] as? JsonArray ?: return emptyList()
    return data.flatMap { element ->
        val records = (element as? JsonObject)?.get("RecordDatas") as? JsonArray
            ?: return@flatMap emptyList()
        records.mapNotNull { record -> (record as? JsonObject)?.str("HintInfo") }
    }.filter { it.isNotBlank() }.distinct().take(8)
}

/** 歌词候选：优先取第一条（官方推荐排在最前），返回 id to accesskey */
internal fun parseKugouLyricCandidate(root: JsonObject): Pair<String, String>? {
    val candidates = root["candidates"] as? JsonArray ?: return null
    val first = candidates.firstOrNull() as? JsonObject ?: return null
    val id = first.str("id") ?: return null
    val accessKey = first.str("accesskey") ?: return null
    return id to accessKey
}

internal fun parseKugouLyricContent(root: JsonObject): String? {
    val content = root.str("content") ?: return null
    val decoded = runCatching {
        String(java.util.Base64.getDecoder().decode(content), Charsets.UTF_8)
    }.getOrNull() ?: return null
    return decoded.takeIf { it.isNotBlank() }
}

/** KRC 解码：base64 后是 "krc1" 头 + 16 字节异或键 + zlib（实测形态，纯函数单测喂真样本）。 */
internal fun decodeKugouKrc(root: JsonObject): String? {
    val content = root.str("content") ?: return null
    return runCatching {
        val raw = java.util.Base64.getDecoder().decode(content)
        require(raw.size > 4 && String(raw, 0, 4, Charsets.US_ASCII) == "krc1")
        val xored = ByteArray(raw.size - 4) { i ->
            (raw[i + 4].toInt() xor KRC_KEY[i % KRC_KEY.size].toInt()).toByte()
        }
        java.util.zip.InflaterInputStream(xored.inputStream())
            .readBytes().toString(Charsets.UTF_8)
    }.getOrNull()?.takeIf { it.isNotBlank() }
}

private val KRC_KEY = byteArrayOf(
    0x40, 0x47, 0x61, 0x77, 0x5e, 0x32, 0x74, 0x47,
    0x51, 0x36, 0x31, 0x2d, 0xce.toByte(), 0xd2.toByte(), 0x6e, 0x69,
)

package com.yieyu.core.network.source

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * 酷狗：公开搜索接口 `mobilecdn.kugou.com/api/v3/search/song`。
 *
 * 实测（2026-12-11）：https 连接被关（HTTP 000），只有 http 通；
 * 明文只对这一个域名在守卫层精确放行（见 CleartextPolicy 白名单与
 * network_security_config.xml），搜索只传关键词元数据、不带凭据。
 * 歌曲 id 用 `hash`（解析服务要的形态，归一时转小写）。
 * 封面 `trans_param.union_cover` 的 `{size}` 换 240 并升 https（HEAD 200）。
 * 联想 `searchtip.kugou.com`（https 可用）；歌词 `krcs.kugou.com` 两步
 * （search 拿 id+accesskey → download 拿 Base64 LRC），均匿名实测可用。
 */
@Singleton
class KugouSearchProvider @Inject constructor(
    client: okhttp3.OkHttpClient,
    json: Json,
    accountStore: com.yieyu.core.network.account.PlatformAccountStore,
) : PlatformSearchProvider {

    private val http = PlatformHttp(client, json, accountStore)
    private val jsonParser = json

    override val platform: MusicPlatform = MusicPlatform.KUGOU

    override suspend fun search(keyword: String, page: Int, pageSize: Int): PlatformSearchPage {
        val size = pageSize.coerceIn(1, 100)
        val url = "http://mobilecdn.kugou.com/api/v3/search/song?format=json" +
            "&keyword=${PlatformHttp.encode(keyword.trim())}" +
            "&page=${page.coerceAtLeast(1)}&pagesize=$size&showtype=1"
        val root = http.getJsonObject(url, platform.label)
            ?: throw SourceError(502, "酷狗搜索返回的不是 JSON")
        return parseKugouSearch(root)
    }

    override suspend fun suggest(keyword: String): List<String> {
        val root = try {
            http.getJsonObject(
                "https://searchtip.kugou.com/getSearchTip?keyword=${PlatformHttp.encode(keyword.trim())}",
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
        val hash = song.id.trim().lowercase()
        if (hash.isEmpty()) return null
        return try {
            val keyword = listOf(song.artist, song.title)
                .filter { it.isNotBlank() }.joinToString(" - ")
            val searchUrl = "https://krcs.kugou.com/search?ver=1&man=yes&client=mobi" +
                "&keyword=${PlatformHttp.encode(keyword)}" +
                "&duration=${song.durationMs.coerceAtLeast(0L)}&hash=${PlatformHttp.encode(hash)}"
            val searchRoot = http.getJsonObject(searchUrl, platform.label) ?: return null
            val candidate = parseKugouLyricCandidate(searchRoot) ?: return null
            val downloadUrl = "https://krcs.kugou.com/download?ver=1&client=pc" +
                "&id=${PlatformHttp.encode(candidate.first)}" +
                "&accesskey=${PlatformHttp.encode(candidate.second)}&fmt=lrc&charset=utf8"
            val downloadRoot = http.getJsonObject(downloadUrl, platform.label) ?: return null
            val lrc = parseKugouLyricContent(downloadRoot) ?: return null
            PlatformLyric(lrc = lrc)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }
}

// ---------------------------------------------------------------------------
// 纯函数解析（单测直接喂实测样本）
// ---------------------------------------------------------------------------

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
            altId = item.str("album_audio_id")?.takeIf { it != "0" },
        )
    }.distinctBy { it.id }
    val total = (data.int("total") ?: songs.size).coerceAtLeast(songs.size)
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

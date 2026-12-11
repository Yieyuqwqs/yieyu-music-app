package com.yieyu.core.network.source

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * QQ音乐：正式搜索匿名不可用（实测 2026-12-11：旧 soso 接口 500 空响应，
 * 新 musicu 接口返回成功但空结果），只有 smartbox 联想匿名可用。
 *
 * 所以这是**降级搜索**：单曲只有 songmid/歌名/歌手名（约 4 条、无分页、
 * 无专辑/时长/封面——smartbox 不给 albummid，封面拼法成立也拼不出）。
 * UI 必须明示「降级搜索（信息不全）」，见 [MusicPlatform.capabilityNote]。
 * 歌词接口匿名可用，但必须带 Referer（缺失回 -1310）。
 */
@Singleton
class QqSearchProvider @Inject constructor(
    client: okhttp3.OkHttpClient,
    json: Json,
) : PlatformSearchProvider {

    private val http = PlatformHttp(client, json)

    override val platform: MusicPlatform = MusicPlatform.QQ

    override suspend fun search(keyword: String, page: Int, pageSize: Int): PlatformSearchPage {
        // smartbox 无分页语义：第 2 页起如实返回空，避免无限加载同一批
        if (page.coerceAtLeast(1) > 1) return PlatformSearchPage(emptyList(), 0)
        val root = smartbox(keyword)
            ?: throw SourceError(502, "QQ音乐联想接口返回的不是 JSON")
        val songs = parseQqSmartboxSongs(root)
        return PlatformSearchPage(songs, songs.size)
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

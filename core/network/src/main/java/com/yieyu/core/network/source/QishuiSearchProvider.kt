package com.yieyu.core.network.source

import com.yieyu.core.domain.repository.MusicPlatform
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * 汽水音乐：单曲直搜匿名为空（实测 2026-12-11，track/track_v2 均空 body），
 * 但「搜歌单 → 歌单详情」可匿名拿到歌曲元数据，且解析服务 `qishui`
 * 实测出链。所以这是**降级搜索**：结果来自相关歌单，未必是原版单曲，
 * UI 明示「降级搜索（经歌单）」。
 *
 * 接口：`api.qishui.com/luna/pc/search/playlist` + `/playlist/detail`，
 * 公共参数 aid/device_platform/channel。封面需拼装：
 * `urls[0] + uri + "~" + template_prefix + "-crop-center:400:400.jpg"`（实测 200）。
 * 歌词/联想接口匿名不可用（404/参数错误），联想用歌单标题降级。
 */
@Singleton
class QishuiSearchProvider @Inject constructor(
    client: okhttp3.OkHttpClient,
    json: Json,
    accountStore: com.yieyu.core.network.account.PlatformAccountStore,
) : PlatformSearchProvider {

    private val http = PlatformHttp(client, json, accountStore)

    override val platform: MusicPlatform = MusicPlatform.QISHUI

    override suspend fun search(keyword: String, page: Int, pageSize: Int): PlatformSearchPage {
        val playlists = searchPlaylists(keyword)
        if (playlists.isEmpty()) return PlatformSearchPage(emptyList(), 0)
        // 每页取 3 个歌单展开；页码映射到歌单批次，避免重复同一批歌
        val batch = playlists.drop((page.coerceAtLeast(1) - 1) * PLAYLISTS_PER_PAGE)
            .take(PLAYLISTS_PER_PAGE)
        if (batch.isEmpty()) return PlatformSearchPage(emptyList(), 0)
        val songs = mutableListOf<PlatformSong>()
        for (playlistId in batch) {
            val detail = try {
                http.getJsonObject(
                    "$BASE/playlist/detail?playlist_id=${PlatformHttp.encode(playlistId)}" +
                        "&cursor=0&cnt=20&$COMMON",
                    platform.label,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } ?: continue
            songs += parseQishuiPlaylistDetail(detail)
        }
        val distinct = songs.distinctBy { it.id }.take(pageSize.coerceIn(1, 100))
        val hasMorePlaylists = playlists.size > page.coerceAtLeast(1) * PLAYLISTS_PER_PAGE
        return PlatformSearchPage(
            songs = distinct,
            total = distinct.size + if (hasMorePlaylists) pageSize else 0,
        )
    }

    override suspend fun suggest(keyword: String): List<String> = try {
        val root = http.getJsonObject(
            "$BASE/search/playlist?q=${PlatformHttp.encode(keyword.trim())}" +
                "&cursor=0&search_method=input&$COMMON",
            platform.label,
        )
        root?.let { parseQishuiPlaylistTitles(it) }.orEmpty()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    }

    private suspend fun searchPlaylists(keyword: String): List<String> {
        val root = http.getJsonObject(
            "$BASE/search/playlist?q=${PlatformHttp.encode(keyword.trim())}" +
                "&cursor=0&search_method=input&$COMMON",
            platform.label,
        ) ?: throw SourceError(502, "汽水音乐搜索返回的不是 JSON")
        return parseQishuiPlaylistIds(root)
    }

    private companion object {
        const val BASE = "https://api.qishui.com/luna/pc"
        const val COMMON = "aid=386088&device_platform=web&channel=pc_web"
        const val PLAYLISTS_PER_PAGE = 3
    }
}

// ---------------------------------------------------------------------------
// 纯函数解析（单测直接喂实测样本）
// ---------------------------------------------------------------------------

private fun qishuiPlaylistEntities(root: JsonObject): List<JsonObject> {
    val groups = root["result_groups"] as? JsonArray ?: return emptyList()
    return groups.flatMap { group ->
        val data = (group as? JsonObject)?.get("data") as? JsonArray
            ?: return@flatMap emptyList()
        data.mapNotNull { item ->
            ((item as? JsonObject)?.get("entity") as? JsonObject)
                ?.get("playlist") as? JsonObject
        }
    }
}

internal fun parseQishuiPlaylistIds(root: JsonObject): List<String> =
    qishuiPlaylistEntities(root).mapNotNull { it.str("id") }.distinct()

internal fun parseQishuiPlaylistTitles(root: JsonObject): List<String> =
    qishuiPlaylistEntities(root).mapNotNull { it.str("title") }
        .filter { it.isNotBlank() }.distinct().take(8)

internal fun parseQishuiPlaylistDetail(root: JsonObject): List<PlatformSong> {
    val resources = root["media_resources"] as? JsonArray ?: return emptyList()
    return resources.mapNotNull { element ->
        val track = (((element as? JsonObject)?.get("entity") as? JsonObject)
            ?.get("track_wrapper") as? JsonObject)?.get("track") as? JsonObject
            ?: return@mapNotNull null
        val id = track.str("id") ?: return@mapNotNull null
        val name = track.str("name") ?: return@mapNotNull null
        val artistItems = (track["artists"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }.orEmpty()
        val artists = artistItems.mapNotNull { it.str("name") }
        val album = track["album"] as? JsonObject
        PlatformSong(
            id = id,
            name = name,
            artists = artists,
            album = album?.str("name"),
            albumId = album?.str("id")?.takeIf { it != "0" },
            artistId = artistItems.firstOrNull()?.str("id")?.takeIf { it != "0" },
            cover = qishuiCoverUrl(album?.get("url_cover") as? JsonObject),
            durationMs = (track.long("duration") ?: 0L).coerceAtLeast(0L),
        )
    }.distinctBy { it.id }
}

/** urls[0] + uri + "~" + template_prefix + "-crop-center:400:400.jpg"（不拼模板实测 400） */
internal fun qishuiCoverUrl(cover: JsonObject?): String? {
    if (cover == null) return null
    val uri = cover.str("uri") ?: return null
    val urls = cover["urls"] as? JsonArray ?: return null
    val base = urls.firstOrNull()
        ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
        ?.takeIf { it.isNotBlank() } ?: return null
    val template = cover.str("template_prefix") ?: return null
    return "$base$uri~$template-crop-center:400:400.jpg"
}

package com.yieyu.core.network.source

import com.yieyu.core.domain.repository.MusicPlatform
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * 汽水音乐：`luna/pc/search/all` 单曲直搜匿名实测可用（2026-12-11，
 * result_groups 里 tracks 组字段齐全；search/track 空 body、
 * search/track_v2 回 ERR_INVALID_PARAM，都不走）。
 * search/all 无有效分页游标（next_cursor 实测为空），第 2 页起退回
 * 「搜歌单 → 歌单详情」展开，避免重复第一页冒充下一页。
 *
 * 封面需拼装：`urls[0] + uri + "~" + template_prefix +
 * "-crop-center:400:400.jpg"`（实测 200）。
 * 歌词匿名不可用（h5 track_v2 的 lyric 无 content），联想用歌单标题降级。
 * 播放直连见 [DirectPlayResolver]（版权曲目匿名只有试听，如实拦截）。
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
        if (page.coerceAtLeast(1) == 1) {
            val root = http.getJsonObject(
                "$BASE/search/all?q=${PlatformHttp.encode(keyword.trim())}" +
                    "&cursor=0&search_method=input&$COMMON",
                platform.label,
            ) ?: throw SourceError(502, "汽水音乐搜索返回的不是 JSON")
            val songs = parseQishuiSearchAllTracks(root)
            if (songs.isNotEmpty()) {
                val distinct = songs.distinctBy { it.id }.take(pageSize.coerceIn(1, 100))
                // search/all 不给总数/游标：total 如实未知（0），
                // 明确声明还有下一页（第 2 页走歌单展开），
                // 不合成相对 total 冒充绝对总数截断分页
                return PlatformSearchPage(distinct, total = 0, hasMore = true)
            }
            // 直搜无结果时落到歌单展开兜底，不直接判空
        }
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
        // 还有没有下一批歌单 provider 自己知道：显式声明，
        // total 未知不合成（旧合成值在第 2 页起被绝对口径截断）
        return PlatformSearchPage(
            songs = distinct,
            total = 0,
            hasMore = hasMorePlaylists,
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
        parseQishuiTrack(track)
    }.distinctBy { it.id }
}

/** search/all 的 tracks 组：entity.track 与歌单详情的 track 同形态 */
internal fun parseQishuiSearchAllTracks(root: JsonObject): List<PlatformSong> {
    val groups = root["result_groups"] as? JsonArray ?: return emptyList()
    return groups.flatMap { group ->
        val groupObj = group as? JsonObject ?: return@flatMap emptyList()
        if (groupObj.str("id") != "tracks") return@flatMap emptyList()
        val data = groupObj["data"] as? JsonArray ?: return@flatMap emptyList()
        data.mapNotNull { item ->
            val track = ((item as? JsonObject)?.get("entity") as? JsonObject)
                ?.get("track") as? JsonObject ?: return@mapNotNull null
            parseQishuiTrack(track)
        }
    }.distinctBy { it.id }
}

private fun parseQishuiTrack(track: JsonObject): PlatformSong? {
    val id = track.str("id") ?: return null
    val name = track.str("name") ?: return null
    val artistItems = (track["artists"] as? JsonArray)
        ?.mapNotNull { it as? JsonObject }.orEmpty()
    val album = track["album"] as? JsonObject
    return PlatformSong(
        id = id,
        name = name,
        artists = artistItems.mapNotNull { it.str("name") },
        album = album?.str("name"),
        albumId = album?.str("id")?.takeIf { it != "0" },
        artistId = artistItems.firstOrNull()?.str("id")?.takeIf { it != "0" },
        cover = qishuiCoverUrl(album?.get("url_cover") as? JsonObject),
        durationMs = (track.long("duration") ?: 0L).coerceAtLeast(0L),
    )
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

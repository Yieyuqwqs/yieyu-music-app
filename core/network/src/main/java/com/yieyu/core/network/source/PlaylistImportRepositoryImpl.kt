package com.yieyu.core.network.source

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.ImportedPlaylist
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.PlaylistImportException
import com.yieyu.core.domain.repository.PlaylistImportRepository
import com.yieyu.core.domain.util.PlaylistImportLinkParser
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 歌单导入的数据层：只读元数据，匿名接口，不带任何 cookie/登录态。
 *
 * 2026-12-11 本机匿名实测（只探元数据）：
 * - 网易云 `GET music.163.com/api/v6/playlist/detail?id=3778678`
 *   → HTTP 200，code=200，trackCount=200、trackIds 全量 200、tracks 只回 10 首；
 *   再按 trackIds 分批走已有 `/api/song/detail` 补全（3 个 id 实测回 3 首）。
 *   不存在的 id → HTTP 200 但 code=404「歌单不存在」。
 * - QQ `GET c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg
 *   ?type=1&json=1&utf8=1&onlysong=0&new_format=1&disstid=7011264340&format=json`
 *   （带 Referer: y.qq.com）→ HTTP 200，code=0，dissname/songnum=76，
 *   songlist 全量（mid/name/singer[]/album{mid,name}/interval 秒）。
 *   `song_begin/song_num` 分页有效（begin=70&num=10 → 回 6 首）。
 *   不存在的 id → code=10、cdlist 为空。
 * - QQ 专辑封面拼法 `y.gtimg.cn/music/photo_new/T002R300x300M000{albummid}.jpg`
 *   实测 HEAD 200 image/jpeg。
 *
 * 边界如实：私密歌单/需登录歌单匿名拿不到，失败原因原样给用户；
 * QQ 歌曲导入后能否播放取决于解析服务（当前 QQ 解析被拒，UI 需明示）。
 */
@Singleton
class PlaylistImportRepositoryImpl @Inject constructor(
    private val netease: NeteaseApi,
    private val client: OkHttpClient,
    json: Json,
    accountStore: com.yieyu.core.network.account.PlatformAccountStore,
) : PlaylistImportRepository {

    private val http = PlatformHttp(client, json, accountStore)

    override suspend fun fetch(platform: MusicPlatform, playlistId: String): ImportedPlaylist {
        val id = playlistId.trim()
        if (id.isEmpty() || !id.all { it.isDigit() }) {
            throw PlaylistImportException("歌单 ID 不对：应为纯数字")
        }
        return when (platform) {
            MusicPlatform.NETEASE -> fetchNetease(id)
            MusicPlatform.QQ -> fetchQq(id)
            else -> throw PlaylistImportException("暂只支持导入网易云和 QQ 的歌单")
        }
    }

    private suspend fun fetchNetease(id: String): ImportedPlaylist {
        val detail = try {
            netease.playlistDetail(id)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SourceError) {
            throw PlaylistImportException(
                when (e.code) {
                    404 -> "网易云歌单不存在，或是私密歌单（匿名接口看不到）"
                    403, 401 -> "网易云拒绝了这次请求（可能需要登录或触发了风控），稍后再试"
                    else -> "拉取网易云歌单失败：${e.message}"
                },
            )
        } catch (e: Exception) {
            throw PlaylistImportException("拉取网易云歌单失败：${e.message ?: "网络错误"}")
        } ?: throw PlaylistImportException("网易云歌单不存在，或是私密歌单（匿名接口看不到）")

        val trackIds = detail.trackIds.take(MAX_TRACKS)
        // 分批补详情（songsByIds 内部已按 50 切片并保持入参顺序）；
        // 下架的歌详情里会静默消失，差额计入 missingCount 如实告知
        val songs = netease.songsByIds(trackIds).map { it.toImportedSong() }
        return ImportedPlaylist(
            platform = MusicPlatform.NETEASE,
            playlistId = detail.id,
            name = detail.name.ifBlank { "网易云歌单 $id" },
            creator = detail.creator,
            coverUrl = detail.cover,
            declaredTrackCount = maxOf(detail.trackCount, detail.trackIds.size),
            songs = songs,
        )
    }

    private suspend fun fetchQq(id: String): ImportedPlaylist {
        var name: String? = null
        var creator: String? = null
        var cover: String? = null
        var declared = 0
        val songs = ArrayList<Song>()
        var begin = 0
        while (true) {
            val url = "https://c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg" +
                "?type=1&json=1&utf8=1&onlysong=0&new_format=1" +
                "&${PlaylistImportLinkParser.QQ_DISSTID_PARAM}=$id" +
                "&song_begin=$begin&song_num=$QQ_PAGE_SIZE&format=json"
            val root = try {
                http.getJsonObject(url, "QQ音乐", headers = mapOf("Referer" to "https://y.qq.com/"))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: SourceError) {
                throw PlaylistImportException("拉取 QQ 歌单失败：${e.message}")
            } catch (e: Exception) {
                throw PlaylistImportException("拉取 QQ 歌单失败：${e.message ?: "网络错误"}")
            } ?: throw PlaylistImportException("QQ 歌单接口返回的不是 JSON，稍后再试")

            val page = parseQqPlaylistPage(root)
                ?: throw PlaylistImportException(
                    "QQ 歌单不存在，或是私密歌单（匿名接口看不到）",
                )
            if (name == null) {
                name = page.name
                creator = page.creator
                cover = page.coverUrl
                declared = page.declaredTrackCount
            }
            songs += page.songs
            begin += page.rawSongCount
            // 拉满 / 接口不再给 / 到上限，任一满足就停；rawSongCount 为 0 防死循环
            if (page.rawSongCount == 0 || begin >= declared || songs.size >= MAX_TRACKS) break
        }
        return ImportedPlaylist(
            platform = MusicPlatform.QQ,
            playlistId = id,
            name = name?.ifBlank { null } ?: "QQ 歌单 $id",
            creator = creator,
            coverUrl = cover,
            declaredTrackCount = declared,
            songs = songs.distinctBy { it.id }.take(MAX_TRACKS),
        )
    }

    override suspend fun resolveShortLink(url: String): String {
        // 只跟已知短链域名，且最终落点必须是已知平台域名：
        // 用户粘的任意 URL 不能让 App 变成通用跳转器
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull()
        if (!PlaylistImportLinkParser.isHostOrSubdomain(
                host,
                PlaylistImportLinkParser.NETEASE_SHORT_HOST,
            )
        ) {
            throw PlaylistImportException("不支持这个短链域名")
        }
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", com.yieyu.core.domain.util.HttpDefaults.USER_AGENT)
            .get()
            .build()
        val finalUrl = withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    response.request.url.toString()
                }
            } catch (e: IOException) {
                throw PlaylistImportException("短链打开失败：${e.message ?: "网络错误"}")
            }
        }
        val finalHost = runCatching { java.net.URI(finalUrl).host?.lowercase() }.getOrNull()
        if (!PlaylistImportLinkParser.isHostOrSubdomain(
                finalHost,
                PlaylistImportLinkParser.NETEASE_HOST,
            )
        ) {
            throw PlaylistImportException("短链没有跳转到网易云歌单页")
        }
        return finalUrl
    }

    private fun NeteaseSong.toImportedSong(): Song = Song(
        id = id,
        title = name,
        artist = artist,
        album = album,
        albumId = albumId,
        artistId = artistId,
        coverUrl = cover,
        durationMs = durationMs,
        source = MusicPlatform.NETEASE,
    )

    private companion object {
        /** 单次导入曲目上限（与本地歌单上限对齐） */
        const val MAX_TRACKS = 5_000
        const val QQ_PAGE_SIZE = 200
    }
}

/** QQ 歌单一页的解析结果 */
internal data class QqPlaylistPage(
    val name: String?,
    val creator: String?,
    val coverUrl: String?,
    val declaredTrackCount: Int,
    /** 本页接口实际给的条目数（含解析时被丢掉的），分页推进以它为准 */
    val rawSongCount: Int,
    val songs: List<Song>,
)

/**
 * QQ cdinfo 响应解析（纯函数，单测喂脱敏样本）。
 * code != 0 或 cdlist 为空 → null（不存在/私密，调用方给人话）。
 */
internal fun parseQqPlaylistPage(root: JsonObject): QqPlaylistPage? {
    val code = root.int("code") ?: 0
    if (code != 0) return null
    val cd = ((root["cdlist"] as? JsonArray)?.firstOrNull() as? JsonObject) ?: return null
    val songList = (cd["songlist"] as? JsonArray).orEmpty()
    val songs = songList.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        // mid 是 songmid（解析要的形态，大小写敏感）；没有 mid 的条目播不了，直接丢
        val mid = item.str("mid") ?: return@mapNotNull null
        val name = item.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val singers = (item["singer"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()
        val album = item["album"] as? JsonObject
        val albumMid = album?.str("mid")?.takeIf { it.isNotBlank() }
        Song(
            id = mid,
            title = name,
            artist = singers.mapNotNull { it.str("name") }
                .filter { it.isNotBlank() }.joinToString("/"),
            album = album?.str("name")?.takeIf { it.isNotBlank() },
            albumId = albumMid,
            artistId = singers.firstOrNull()?.str("mid")?.takeIf { it.isNotBlank() },
            // 专辑封面拼法实测可用；没有 albummid 就留空，不编造
            coverUrl = albumMid?.let {
                "https://y.gtimg.cn/music/photo_new/T002R300x300M000$it.jpg"
            },
            durationMs = ((item.long("interval") ?: 0L).coerceAtLeast(0L)) * 1000L,
            source = MusicPlatform.QQ,
        )
    }
    return QqPlaylistPage(
        name = cd.str("dissname")?.takeIf { it.isNotBlank() },
        creator = cd.str("nickname")?.takeIf { it.isNotBlank() },
        coverUrl = cd.str("logo")?.takeIf { it.isNotBlank() }
            ?.let { SourceProtocol.toHttps(it) },
        declaredTrackCount = (cd.int("songnum") ?: songs.size).coerceAtLeast(0),
        rawSongCount = songList.size,
        songs = songs,
    )
}

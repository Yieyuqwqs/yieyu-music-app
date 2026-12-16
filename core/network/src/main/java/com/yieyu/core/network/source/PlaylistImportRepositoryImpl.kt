package com.yieyu.core.network.source

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.ImportedPlaylist
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.PlaylistImportException
import com.yieyu.core.domain.repository.PlaylistImportRepository
import com.yieyu.core.domain.util.PlaylistImportLinkParser
import com.yieyu.core.domain.util.SensitiveStrings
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

/** 歌单导入的数据层：只读元数据，匿名接口，不带任何 cookie/登录态。 */
@Singleton
class PlaylistImportRepositoryImpl @Inject constructor(
    private val netease: NeteaseApi,
    private val client: OkHttpClient,
    json: Json,
    private val accountStore: com.yieyu.core.network.account.PlatformAccountStore,
) : PlaylistImportRepository {

    private val http = PlatformHttp(client, json, accountStore)

    override suspend fun fetch(platform: MusicPlatform, playlistId: String): ImportedPlaylist {
        val id = playlistId.trim()
            .takeIf { it.isNotEmpty() && it.all { ch -> ch.isDigit() } }
            ?: throw PlaylistImportException("歌单 ID 不对：应为纯数字")
        return when (platform) {
            MusicPlatform.NETEASE -> fetchNetease(id)
            MusicPlatform.QQ -> fetchQq(id)
            MusicPlatform.KUGOU -> fetchKugou(id)
            MusicPlatform.KUWO -> fetchKuwo(id)
            MusicPlatform.BILIBILI -> fetchBilibili(id)
            else -> throw PlaylistImportException("暂不支持导入${platform.label}的歌单")
        }
    }

    /** 酷狗歌单曲目。 */
    private suspend fun fetchKugou(id: String): ImportedPlaylist {
        val songs = ArrayList<Song>()
        var declared = 0
        var page = 1
        var morePages = true
        while (morePages && songs.size < MAX_TRACKS) {
            val root = try {
                http.getJsonObject(
                    "${SensitiveStrings.mobilecdnKugouSpecialSong}?format=json" +
                        "&specialid=$id&page=$page&pagesize=$KUGOU_PAGE_SIZE" +
                        "&area_code=1&plat=0&version=9108",
                    "酷狗音乐",
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            val parsed = root?.let { parseKugouSpecialPage(it) }
            parsed?.let {
                declared = it.first
                songs += it.second
            }
            // 拉取失败/空页/已拉满任一成立就停，续页状态进循环条件
            morePages = parsed?.second?.isNotEmpty() == true &&
                songs.size < declared
            page++
        }
        return songs.takeIf { it.isNotEmpty() }?.let {
            ImportedPlaylist(
                platform = MusicPlatform.KUGOU,
                playlistId = id,
                name = "酷狗歌单 $id",
                declaredTrackCount = maxOf(declared, songs.size),
                songs = songs.distinctBy { it.id }.take(MAX_TRACKS),
            )
        } ?: fetchKugouCloudList(id)
    }

    private suspend fun fetchKugouCloudList(id: String): ImportedPlaylist {
        val cookie = accountStore.cookieForPurpose(
            MusicPlatform.KUGOU,
            com.yieyu.core.domain.repository.CredentialPurpose.SYNC_PLAYLISTS,
        )
        val userid = accountStore.extra(MusicPlatform.KUGOU, "userid")
            ?: com.yieyu.core.network.account.CookieHeaders.value(cookie, "userid")
        val token = com.yieyu.core.network.account.CookieHeaders.value(cookie, "token")
        val session = listOfNotNull(
            userid?.takeIf { it.isNotBlank() },
            token?.takeIf { it.isNotBlank() },
        ).takeIf {
            it.size == 2 && accountStore.account(MusicPlatform.KUGOU).isLoggedIn
        } ?: throw PlaylistImportException(
            "酷狗歌单不存在/是私密歌单，或这是个人歌单（需先登录酷狗再导入）",
        )
        val root = try {
            http.getJsonObject(
                KugouGateway.signedUrl(
                    SensitiveStrings.kugouGetListAllFile,
                    session[0],
                    session[1],
                    mapOf("listid" to id, "page" to "1", "pagesize" to MAX_TRACKS.toString()),
                ),
                "酷狗音乐",
                headers = KugouGateway.HEADERS,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw PlaylistImportException("拉取酷狗个人歌单失败：${e.message ?: "网络错误"}")
        } ?: throw PlaylistImportException("酷狗个人歌单接口返回的不是 JSON")
        return parseKugouCloudList(root, id)
            ?: throw PlaylistImportException(
                "酷狗个人歌单拉取被服务端拒绝（error_code=${root.int("error_code")}），" +
                    "登录可能已过期或触发风控",
            )
    }

    /** 酷我歌单曲目：nplserver getlistinfo（匿名实测 2026-12-11：result=ok、
     * total/musiclist 齐全）。 */
    private suspend fun fetchKuwo(id: String): ImportedPlaylist {
        val songs = ArrayList<Song>()
        var name: String? = null
        var cover: String? = null
        var declared = 0
        var pn = 0
        var morePages = true
        while (morePages && songs.size < MAX_TRACKS) {
            val root = try {
                http.getJsonObject(
                    "${SensitiveStrings.nplserverKuwoPlSvc}?op=getlistinfo&pid=$id" +
                        "&pn=$pn&rn=$KUWO_PAGE_SIZE&encode=utf-8&keyset=pl2012" +
                        "&identity=kuwo&pcmp4=1&vipver=MUSIC_9.1.1.2_W1&newver=1",
                    "酷我音乐",
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                throw PlaylistImportException("拉取酷我歌单失败：${e.message ?: "网络错误"}")
            } ?: throw PlaylistImportException("酷我歌单接口返回的不是 JSON")
            val page = parseKuwoPlaylistPage(root)
                ?: throw PlaylistImportException("酷我歌单不存在，或是私密歌单")
            // 首屏捕获：name 仍为空时每页都刷新封面/总数，与原口径一致
            name = name ?: page.name.also {
                cover = page.coverUrl
                declared = page.declaredTrackCount
            }
            songs += page.songs
            morePages = page.songs.isNotEmpty() && songs.size < declared
            pn++
        }
        return ImportedPlaylist(
            platform = MusicPlatform.KUWO,
            playlistId = id,
            name = name?.ifBlank { null } ?: "酷我歌单 $id",
            coverUrl = cover,
            declaredTrackCount = maxOf(declared, songs.size),
            songs = songs.distinctBy { it.id }.take(MAX_TRACKS),
        )
    }

    /** 哔哩收藏夹曲目：x/v3/fav/resource/list（公开协议；
     * 私密收藏夹靠 PlatformHttp 白名单带登录 cookie）。 */
    private suspend fun fetchBilibili(id: String): ImportedPlaylist {
        val songs = ArrayList<Song>()
        var name: String? = null
        var cover: String? = null
        var declared = 0
        var pn = 1
        var morePages = true
        while (morePages && songs.size < MAX_TRACKS) {
            val root = try {
                http.getJsonObject(
                    SensitiveStrings.bilibiliFavResourceList +
                        "?media_id=$id&pn=$pn&ps=$BILIBILI_PAGE_SIZE&platform=web",
                    "哔哩哔哩",
                    headers = mapOf(
                        "User-Agent" to
                            SensitiveStrings.desktopChromeUserAgent,
                        "Referer" to SensitiveStrings.spaceBilibili,
                    ),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                throw PlaylistImportException("拉取哔哩收藏夹失败：${e.message ?: "网络错误"}")
            } ?: throw PlaylistImportException("哔哩收藏夹接口返回的不是 JSON")
            root.int("code")?.takeIf { it != 0 }?.let { code ->
                throw PlaylistImportException(
                    "哔哩收藏夹拉取被拒绝（code=$code），可能是私密收藏夹（需登录）或不存在",
                )
            }
            val page = parseBilibiliFavPage(root)
            name = name ?: page.name.also {
                cover = page.coverUrl
                declared = page.declaredTrackCount
            }
            songs += page.songs
            morePages = page.rawCount != 0 &&
                pn * BILIBILI_PAGE_SIZE < declared
            pn++
        }
        return ImportedPlaylist(
            platform = MusicPlatform.BILIBILI,
            playlistId = id,
            name = name?.ifBlank { null } ?: "哔哩收藏夹 $id",
            coverUrl = cover,
            declaredTrackCount = maxOf(declared, songs.size),
            songs = songs.distinctBy { it.id }.take(MAX_TRACKS),
        )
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
        var morePages = true
        while (morePages) {
            val url = SensitiveStrings.cYQqQzoneUccGetcdinfoByidsCp +
                "?type=1&json=1&utf8=1&onlysong=0&new_format=1" +
                "&${PlaylistImportLinkParser.QQ_DISSTID_PARAM}=$id" +
                "&song_begin=$begin&song_num=$QQ_PAGE_SIZE&format=json"
            val root = try {
                http.getJsonObject(url, "QQ音乐", headers = mapOf("Referer" to SensitiveStrings.qqOrigin))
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
            name = name ?: page.name.also {
                creator = page.creator
                cover = page.coverUrl
                declared = page.declaredTrackCount
            }
            songs += page.songs
            begin += page.rawSongCount
            // 拉满 / 接口不再给 / 到上限，任一满足就停；rawSongCount 为 0 防死循环
            morePages = page.rawSongCount != 0 && begin < declared &&
                songs.size < MAX_TRACKS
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
        runCatching { java.net.URI(url).host?.lowercase() }.getOrNull()
            .takeIf {
                PlaylistImportLinkParser.isHostOrSubdomain(
                    it,
                    PlaylistImportLinkParser.NETEASE_SHORT_HOST,
                )
            } ?: throw PlaylistImportException("不支持这个短链域名")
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
        runCatching { java.net.URI(finalUrl).host?.lowercase() }.getOrNull()
            .takeIf {
                PlaylistImportLinkParser.isHostOrSubdomain(
                    it,
                    PlaylistImportLinkParser.NETEASE_HOST,
                )
            } ?: throw PlaylistImportException("短链没有跳转到网易云歌单页")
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
        releaseYear = releaseYear,
    )

    private companion object {
        /** 单次导入曲目上限（与本地歌单上限对齐） */
        const val MAX_TRACKS = 5_000
        const val QQ_PAGE_SIZE = 200
        const val KUGOU_PAGE_SIZE = 100
        const val KUWO_PAGE_SIZE = 100
        const val BILIBILI_PAGE_SIZE = 20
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

/** QQ cdinfo 响应解析（纯函数，单测喂脱敏样本）。code != 0 或 cdlist 为空 →
 * null（不存在/私密，调用方给人话）。 */
internal fun parseQqPlaylistPage(root: JsonObject): QqPlaylistPage? {
    val cd = ((root["cdlist"] as? JsonArray)?.firstOrNull() as? JsonObject)
        ?.takeIf { (root.int("code") ?: 0) == 0 } ?: return null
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
                "${SensitiveStrings.yGtimgMusicPhotoNewT002R300x300M000}$it.jpg"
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

/** 酷狗公开歌单一页：返回 总数 to 歌曲；status!=1 返回 null */
internal fun parseKugouSpecialPage(root: JsonObject): Pair<Int, List<Song>>? {
    val data = (root["data"] as? JsonObject)
        ?.takeIf { root.int("status") == 1 } ?: return null
    val info = (data["info"] as? JsonArray).orEmpty()
    val songs = info.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val hash = item.str("hash")?.lowercase() ?: return@mapNotNull null
        // filename 形如「歌手 - 歌名」，songname 字段实测常缺失
        val filename = item.str("filename")?.takeIf { it.isNotBlank() }
        val title = item.str("songname")?.takeIf { it.isNotBlank() }
            ?: filename?.substringAfter(" - ", filename)?.trim()
            ?: return@mapNotNull null
        val artist = item.str("singername")?.takeIf { it.isNotBlank() }
            ?: filename?.substringBefore(" - ", "")?.trim().orEmpty()
        Song(
            id = hash,
            title = title,
            artist = artist,
            albumId = item.str("album_id")?.takeIf { it != "0" },
            durationMs = (item.long("duration") ?: 0L).coerceAtLeast(0L) * 1000L,
            source = MusicPlatform.KUGOU,
            platformAltId = item.str(SensitiveStrings.kugouAlbumAudioIdField)?.takeIf { it != "0" },
        )
    }
    return (data.int("total") ?: songs.size).coerceAtLeast(songs.size) to songs
}

/** 酷狗个人云歌单（gateway get_list_all_file，待真机验证）。 */
internal fun parseKugouCloudList(root: JsonObject, playlistId: String): ImportedPlaylist? {
    val data = (root["data"] as? JsonObject)
        ?.takeIf { root.int("status") == 1 } ?: return null
    val info = ((data["info"] as? JsonArray) ?: (data["files"] as? JsonArray)).orEmpty()
    val songs = info.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val hash = item.str("hash")?.lowercase() ?: return@mapNotNull null
        val filename = item.str("filename")?.takeIf { it.isNotBlank() }
        val title = item.str("name")?.takeIf { it.isNotBlank() }
            ?: item.str("songname")?.takeIf { it.isNotBlank() }
            ?: filename?.substringAfter(" - ", filename)?.trim()
            ?: return@mapNotNull null
        Song(
            id = hash,
            title = title,
            artist = item.str("singername")?.takeIf { it.isNotBlank() }
                ?: filename?.substringBefore(" - ", "")?.trim().orEmpty(),
            albumId = item.str("album_id")?.takeIf { it != "0" },
            durationMs = (item.long("duration") ?: 0L).coerceAtLeast(0L) * 1000L,
            source = MusicPlatform.KUGOU,
            platformAltId = item.str(SensitiveStrings.kugouAlbumAudioIdField)?.takeIf { it != "0" },
        )
    }.distinctBy { it.id }
    return ImportedPlaylist(
        platform = MusicPlatform.KUGOU,
        playlistId = playlistId,
        name = data.str("name")?.takeIf { it.isNotBlank() } ?: "酷狗歌单 $playlistId",
        declaredTrackCount = (data.int("count") ?: songs.size).coerceAtLeast(songs.size),
        songs = songs,
    )
}

internal data class KuwoPlaylistPage(
    val name: String?,
    val coverUrl: String?,
    val declaredTrackCount: Int,
    val songs: List<Song>,
)

/** 酷我 nplserver 一页；result!=ok 或 total=0 且无曲目返回 null（不存在/私密） */
internal fun parseKuwoPlaylistPage(root: JsonObject): KuwoPlaylistPage? {
    val musicList = (root["musiclist"] as? JsonArray).orEmpty()
    val total = root.int("total") ?: musicList.size
    val songs = musicList.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item.str("id")?.removePrefix("MUSIC_")?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        val name = item.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        Song(
            id = id,
            title = name,
            artist = item.str("artist").orEmpty(),
            album = item.str("album")?.takeIf { it.isNotBlank() },
            coverUrl = item.str("albumpic")?.takeIf { it.isNotBlank() }
                ?.let { SourceProtocol.toHttps(it) },
            durationMs = (item.long("duration") ?: 0L).coerceAtLeast(0L) * 1000L,
            source = MusicPlatform.KUWO,
        )
    }
    return KuwoPlaylistPage(
        name = root.str("title")?.takeIf { it.isNotBlank() },
        coverUrl = root.str("pic")?.takeIf { it.isNotBlank() }
            ?.let { SourceProtocol.toHttps(it) },
        declaredTrackCount = total.coerceAtLeast(songs.size),
        songs = songs,
    ).takeIf {
        root.str("result") == "ok" && (total != 0 || musicList.isNotEmpty())
    }
}

internal data class BilibiliFavPage(
    val name: String?,
    val coverUrl: String?,
    val declaredTrackCount: Int,
    val rawCount: Int,
    val songs: List<Song>,
)

/** 哔哩收藏夹一页；失效视频跳过（rawCount 含失效条目，分页以它推进） */
internal fun parseBilibiliFavPage(root: JsonObject): BilibiliFavPage {
    val data = root["data"] as? JsonObject
    val info = data?.get("info") as? JsonObject
    val medias = (data?.get("medias") as? JsonArray).orEmpty()
    val songs = medias.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        // attr bit0=失效；标题占位同理，导入了也播不了
        val title = item.str("title")?.takeIf { it.isNotBlank() }
            ?.takeIf { ((item.int("attr") ?: 0) and 1) == 0 && it != "已失效视频" }
            ?: return@mapNotNull null
        val bvid = item.str("bvid")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val upper = item["upper"] as? JsonObject
        Song(
            id = bvid,
            title = title,
            artist = upper?.str("name").orEmpty(),
            artistId = upper?.str("mid")?.takeIf { it != "0" },
            coverUrl = item.str("cover")?.takeIf { it.isNotBlank() }
                ?.let { SourceProtocol.toHttps(it) },
            durationMs = (item.long("duration") ?: 0L).coerceAtLeast(0L) * 1000L,
            source = MusicPlatform.BILIBILI,
            platformAltId = item.str("id")?.takeIf { it != "0" },
        )
    }
    return BilibiliFavPage(
        name = info?.str("title")?.takeIf { it.isNotBlank() },
        coverUrl = info?.str("cover")?.takeIf { it.isNotBlank() }
            ?.let { SourceProtocol.toHttps(it) },
        declaredTrackCount = (info?.int("media_count") ?: songs.size).coerceAtLeast(0),
        rawCount = medias.size,
        songs = songs,
    )
}

package com.yieyu.core.network.source

import com.yieyu.core.domain.model.MvQualityOption
import com.yieyu.core.domain.model.MvStream
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MvRepository
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.network.account.PlatformAccountStore
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** MV 取链第一批：网易/酷狗/哔哩。只认官方 MV，查不到返回 null。 */
@Singleton
class MvRepositoryImpl @Inject constructor(
    client: okhttp3.OkHttpClient,
    json: Json,
    accountStore: PlatformAccountStore,
) : MvRepository {

    private val http = PlatformHttp(client, json, accountStore)

    override suspend fun mvFor(song: Song): MvStream? = when (song.source) {
        MusicPlatform.NETEASE -> neteaseMv(song)
        MusicPlatform.KUGOU -> kugouMv(song)
        MusicPlatform.BILIBILI -> bilibiliMv(song)
        else -> null
    }

    private suspend fun neteaseMv(song: Song): MvStream? {
        val detail = http.getJsonObject(
            SensitiveStrings.neteaseOrigin +
                "${SensitiveStrings.neteaseSongDetail}?ids=[${PlatformHttp.encode(song.id)}]",
            MusicPlatform.NETEASE.label,
            headers = mapOf("Referer" to SensitiveStrings.neteaseOriginSlash),
        ) ?: return null
        val mvId = parseNeteaseMvId(detail) ?: return null
        val options = listOf(720, 480, 240).mapNotNull { resolution ->
            val root = runCatching {
                http.getJsonObject(
                    SensitiveStrings.neteaseOrigin +
                        "${SensitiveStrings.neteaseMvUrl}?id=$mvId&r=$resolution",
                    MusicPlatform.NETEASE.label,
                    headers = mapOf("Referer" to SensitiveStrings.neteaseOriginSlash),
                )
            }.getOrNull()
            root?.let { parseNeteaseMvUrl(it) }
                ?.let { MvQualityOption("${resolution}p", it) }
        }
        return options.takeIf { it.isNotEmpty() }
            ?.let { MvStream(title = song.title, options = it) }
    }

    private suspend fun kugouMv(song: Song): MvStream? {
        val keyword = PlatformHttp.encode("${song.title} ${song.artist}")
        val search = http.getJsonObject(
            "${SensitiveStrings.kugouMvSearch}?keyword=$keyword&page=1&pagesize=10&platform=WebFilter",
            MusicPlatform.KUGOU.label,
        ) ?: return null
        val hash = parseKugouOfficialMvHash(search, song) ?: return null
        val key = MessageDigest.getInstance("MD5")
            .digest((hash + "kugoumvcloud").toByteArray())
            .joinToString("") { "%02x".format(it) }
        val root = http.getJsonObject(
            "${SensitiveStrings.kugouMvTracker}/cmd=100&hash=$hash&key=$key&ismp3=0&ext=mp4",
            MusicPlatform.KUGOU.label,
        ) ?: return null
        val options = parseKugouMvOptions(root)
        return options.takeIf { it.isNotEmpty() }
            ?.let { MvStream(title = song.title, options = it) }
    }

    private suspend fun bilibiliMv(song: Song): MvStream? {
        val (bvid, page) = bilibiliIdParts(song.id) ?: return null
        val pages = BilibiliPagelistCache.get(bvid) ?: run {
            val root = http.getJsonObject(
                "${SensitiveStrings.bilibiliPlayerPagelist}?bvid=${PlatformHttp.encode(bvid)}",
                MusicPlatform.BILIBILI.label,
                headers = BILIBILI_DESKTOP_HEADERS,
            ) ?: return null
            parseBilibiliPagelist(root).also { BilibiliPagelistCache.put(bvid, it) }
        }
        val target = pages.firstOrNull { it.page == page } ?: pages.firstOrNull() ?: return null
        val root = http.getJsonObject(
            "${SensitiveStrings.bilibiliPlayerPlayurl}?bvid=${PlatformHttp.encode(bvid)}" +
                "&cid=${target.cid}&fnval=16&fourk=0&qn=80",
            MusicPlatform.BILIBILI.label,
            headers = BILIBILI_DESKTOP_HEADERS,
        ) ?: return null
        return parseBilibiliMvStream(root, song.title)
    }
}

/** 网易歌曲详情 → mvid；0/缺失就是没有 MV。 */
internal fun parseNeteaseMvId(root: JsonObject): Long? =
    ((root["songs"] as? JsonArray)?.firstOrNull() as? JsonObject)
        ?.long("mvid")?.takeIf { it > 0 }

/** 网易 MV 取链响应 → 直链；验证墙/无链返回 null 降档。 */
internal fun parseNeteaseMvUrl(root: JsonObject): String? =
    (root["data"] as? JsonObject)?.str("url")
        ?.takeIf { SourceProtocol.isValidHttpUrl(it) }

/** 酷狗 MV 搜索 → 官方版 MvHash：IsOfficial=1 且歌名歌手严配，副歌/Live 版不冒充。 */
internal fun parseKugouOfficialMvHash(root: JsonObject, song: Song): String? {
    val lists = ((root["data"] as? JsonObject)?.get("lists") as? JsonArray)
        ?: return null
    return lists.mapNotNull { it as? JsonObject }
        .firstOrNull { item ->
            item.int("IsOfficial") == 1 &&
                item.str("MvName").orEmpty().trim() == song.title.trim() &&
                song.artist.split("/", "、", "&").any { name ->
                    name.trim().isNotEmpty() &&
                        item.str("SingerName").orEmpty().contains(name.trim())
                }
        }
        ?.str("MvHash")?.takeIf { it.isNotBlank() }
}

/** 酷狗 tracker 响应 → 清晰度档位降序。 */
internal fun parseKugouMvOptions(root: JsonObject): List<MvQualityOption> {
    val data = root["mvdata"] as? JsonObject ?: return emptyList()
    return listOf("rq" to "1080p", "sq" to "720p", "hd" to "480p", "sd" to "360p")
        .mapNotNull { (key, label) ->
            (data[key] as? JsonObject)?.str("downurl")
                ?.takeIf { SourceProtocol.isValidHttpUrl(it) }
                ?.let { MvQualityOption(label, it) }
        }
}

/** 哔哩 playurl dash → 视频档位 + 最高码率音频轨。 */
internal fun parseBilibiliMvStream(root: JsonObject, title: String): MvStream? {
    val dash = ((root["data"] as? JsonObject)?.get("dash") as? JsonObject)
        ?: return null
    val videos = (dash["video"] as? JsonArray).orEmpty()
        .mapNotNull { it as? JsonObject }
        .mapNotNull { item ->
            val url = (item.str("baseUrl") ?: item.str("base_url"))
                ?.takeIf { SourceProtocol.isValidHttpUrl(it) } ?: return@mapNotNull null
            Triple(item.int("height") ?: 0, item.long("bandwidth") ?: 0L, url)
        }
        .sortedWith(compareByDescending<Triple<Int, Long, String>> { it.first }
            .thenByDescending { it.second })
        .distinctBy { it.first }
    val audio = parseBilibiliDashStreams(dash)
        .filter { it.kind == BilibiliAudioKind.AAC }
        .maxByOrNull { it.bandwidth }?.url
    return videos.takeIf { it.isNotEmpty() }?.let { list ->
        MvStream(
            title = title,
            options = list.map { MvQualityOption("${it.first}p", it.third) },
            audioUrl = audio,
            headers = BILIBILI_DESKTOP_HEADERS,
        )
    }
}

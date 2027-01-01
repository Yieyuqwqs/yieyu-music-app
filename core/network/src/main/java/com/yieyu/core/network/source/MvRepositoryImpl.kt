package com.yieyu.core.network.source

import com.yieyu.core.domain.model.MvQualityOption
import com.yieyu.core.domain.model.MvStream
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.CredentialPurpose
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MvRepository
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.network.account.CookieHeaders
import com.yieyu.core.network.account.PlatformAccountStore
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** MV 取链全平台：只认本平台这首歌的官方 MV，不跨平台兜底，查不到返回 null。
 * 番茄是听书没有 MV 概念，如实判无不给假入口。 */
@Singleton
class MvRepositoryImpl @Inject constructor(
    client: okhttp3.OkHttpClient,
    private val json: Json,
    private val accountStore: PlatformAccountStore,
) : MvRepository {

    private val http = PlatformHttp(client, json, accountStore)

    override suspend fun mvFor(song: Song): MvStream? = when (song.source) {
        MusicPlatform.NETEASE -> neteaseMv(song)
        MusicPlatform.QQ -> qqMv(song)
        MusicPlatform.KUGOU -> kugouMv(song)
        MusicPlatform.KUWO -> kuwoMv(song)
        MusicPlatform.JOOX -> jooxMv(song)
        MusicPlatform.QISHUI -> qishuiMv(song)
        MusicPlatform.BILIBILI -> bilibiliMv(song)
        MusicPlatform.FANQIE -> null
    }

    private suspend fun neteaseMv(song: Song): MvStream? {
        val detail = http.getJsonObject(
            SensitiveStrings.neteaseOrigin +
                "${SensitiveStrings.neteaseSongDetail}?ids=[${PlatformHttp.encode(song.id)}]",
            MusicPlatform.NETEASE.label,
            headers = mapOf("Referer" to SensitiveStrings.neteaseOriginSlash),
        ) ?: return null
        val mvId = parseNeteaseMvId(detail) ?: return null
        val options = listOf(1080, 720, 480, 240).mapNotNull { resolution ->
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
            "${SensitiveStrings.kugouMvSearch}?keyword=$keyword&page=1&pagesize=30&platform=WebFilter",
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

    /** QQ：本歌详情 mv.vid 优先，详情没挂 MV 时查 QQ 自己的 MV 索引严配；
     * 取链走 GetMvUrls 带本人 musickey，海外出口空链、国内登录态出链。 */
    private suspend fun qqMv(song: Song): MvStream? {
        val detail = runCatching {
            http.getJsonObject(
                "${SensitiveStrings.cYQqV8PlaySingleSong}?songmid=${PlatformHttp.encode(song.id)}" +
                    "&platform=yqq&format=json",
                MusicPlatform.QQ.label,
                headers = mapOf("Referer" to SensitiveStrings.qqOrigin),
            )
        }.getOrNull()
        val smartboxVid = runCatching {
            http.getJsonObject(
                "${SensitiveStrings.cYQqSplcloudFcgiSmartboxNew}?key=" +
                    PlatformHttp.encode("${song.title} ${song.artist}") + "&format=json",
                MusicPlatform.QQ.label,
                headers = mapOf("Referer" to SensitiveStrings.qqOrigin),
            )
        }.getOrNull()?.let { parseQqSmartboxMvVid(it, song) }
        val vid = detail?.let { parseQqDetailMvVid(it) } ?: smartboxVid ?: return null
        val cookie = accountStore.cookieForPurpose(
            MusicPlatform.QQ, CredentialPurpose.SYNC_PLAYLISTS,
        )
        val musickey = cookie?.let {
            CookieHeaders.value(it, SensitiveStrings.qqQmKeystField)
                ?: CookieHeaders.value(it, SensitiveStrings.qqMusicKeyField)
        }
        val uin = accountStore.extra(MusicPlatform.QQ, "uin")
            ?: cookie?.let { CookieHeaders.value(it, "uin")?.removePrefix("o") }
            ?: "0"
        val body = buildJsonObject {
            put("comm", buildJsonObject {
                put("ct", 24)
                put("cv", 0)
                put("guid", UUID.randomUUID().toString().replace("-", ""))
                put("tmeAppID", "qqmusic")
                put("tmeLoginType", listOf(0, 1)[(musickey != null).asBit()])
                put("uin", uin)
                musickey?.let { put(SensitiveStrings.authstField, it) }
            })
            put(SensitiveStrings.qqReq0Field, buildJsonObject {
                put("module", "gosrf.Stream.MvUrlProxy")
                put("method", "GetMvUrls")
                put("param", buildJsonObject {
                    put("vids", buildJsonArray { add(vid) })
                    put("request_type", 10003)
                    put("videoformat", 1)
                    put("format", 264)
                    put("dolby", 1)
                    put("use_new_domain", 1)
                    put("use_ipv6_platform", 0)
                })
            })
        }.toString()
        val root = runCatching {
            http.postText(
                SensitiveStrings.uYQqMusicu,
                MusicPlatform.QQ.label,
                body = body,
                headers = mapOf("Referer" to SensitiveStrings.qqOrigin),
            )
        }.getOrNull()
            ?.let { PlatformHttp.parseJsonObject(it, json) } ?: return null
        return parseQqMvOptions(root, vid).takeIf { it.isNotEmpty() }
            ?.let { MvStream(title = song.title, options = it) }
    }

    /** 酷我：本平台视频索引 ft=video 严配歌名歌手时长，playUrl type=mv 取链带 csrf。 */
    private suspend fun kuwoMv(song: Song): MvStream? {
        val text = runCatching {
            http.getText(
                "${SensitiveStrings.searchKuwoR}?all=" +
                    PlatformHttp.encode("${song.title} ${song.artist}") +
                    "&ft=video&itemset=web_2013&client=kt&pn=0&rn=10" +
                    "&rformat=json&encoding=utf8",
                MusicPlatform.KUWO.label,
            )
        }.getOrNull() ?: return null
        val ids = parseKuwoMvIds(text, song).takeIf { it.isNotEmpty() } ?: return null
        val cookie = accountStore.cookieForPurpose(
            MusicPlatform.KUWO, CredentialPurpose.SYNC_PLAYLISTS,
        )
        val csrf = CookieHeaders.value(cookie, "kw_token")
        val headers = buildMap {
            put("Referer", SensitiveStrings.kuwoOrigin)
            csrf?.takeIf { it.isNotBlank() }?.let { put("csrf", it) }
        }
        val url = ids.firstNotNullOfOrNull { mid ->
            runCatching {
                http.getJsonObject(
                    "${SensitiveStrings.kuwoMvPlayUrl}?mid=$mid&type=mv&httpsStatus=1",
                    MusicPlatform.KUWO.label,
                    headers = headers,
                )
            }.getOrNull()?.let { parseKuwoMvPlayUrl(it) }
        } ?: return null
        return MvStream(
            title = song.title,
            options = listOf(MvQualityOption("MV", url)),
        )
    }

    /** JOOX：本歌 songinfo 自带 MV 字段才播；地区受限时接口判无不绕。 */
    private suspend fun jooxMv(song: Song): MvStream? {
        val country = jooxCountry(
            accountStore.cookieForPurpose(
                MusicPlatform.JOOX, CredentialPurpose.SYNC_PLAYLISTS,
            ),
        )
        val text = runCatching {
            http.getText(
                jooxSongInfoUrl(song.id, country, null),
                MusicPlatform.JOOX.label,
                headers = JooxSearchProvider.JOOX_HEADERS,
            )
        }.getOrNull() ?: return null
        val root = parseJooxJsonObject(text, json) ?: return null
        return parseOwnMvUrl(root)
            ?.let { MvStream(song.title, listOf(MvQualityOption("MV", it))) }
    }

    /** 汽水：本歌 track 自带 MV 字段才播，vid 是音频载体不当 MV。 */
    private suspend fun qishuiMv(song: Song): MvStream? {
        val root = runCatching {
            http.getJsonObject(
                "${SensitiveStrings.qishuiLunaH5Track}?track_id=${PlatformHttp.encode(song.id)}" +
                    "&${SensitiveStrings.qishuiCommonQuery}",
                MusicPlatform.QISHUI.label,
            )
        }.getOrNull() ?: return null
        return parseOwnMvUrl(root)
            ?.let { MvStream(song.title, listOf(MvQualityOption("MV", it))) }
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

/** QQ 本歌详情 → mv.vid；空串就是详情没挂 MV。 */
internal fun parseQqDetailMvVid(root: JsonObject): String? =
    ((root["data"] as? JsonArray)?.firstOrNull() as? JsonObject)
        ?.let { it["mv"] as? JsonObject }
        ?.str("vid")

/** QQ MV 索引 → vid：歌名全等且歌手全等，合唱/Live 版不冒充。 */
internal fun parseQqSmartboxMvVid(root: JsonObject, song: Song): String? {
    val items = (((root["data"] as? JsonObject)?.get("mv") as? JsonObject)
        ?.get("itemlist") as? JsonArray).orEmpty()
    return items.mapNotNull { it as? JsonObject }
        .firstOrNull { item ->
            item.str("name")?.trim() == song.title.trim() &&
                item.str("singer")?.trim() == song.artist.trim()
        }
        ?.str("vid")
}

/** QQ GetMvUrls → 档位降序；空链档位丢弃。 */
internal fun parseQqMvOptions(root: JsonObject, vid: String): List<MvQualityOption> {
    val mp4 = ((((root[SensitiveStrings.qqReq0Field] as? JsonObject)
        ?.get("data") as? JsonObject)?.get(vid) as? JsonObject)
        ?.get("mp4") as? JsonArray).orEmpty()
    return mp4.mapNotNull { it as? JsonObject }
        .mapNotNull { item ->
            val url = listOf("freeflow_url", "url", "comm_url")
                .firstNotNullOfOrNull { key ->
                    (item[key] as? JsonArray).orEmpty()
                        .mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                        .firstOrNull { SourceProtocol.isValidHttpUrl(it) }
                } ?: return@mapNotNull null
            val height = item.int("height") ?: 0
            val label = listOf("${height}p", "档位${item.int("filetype") ?: 0}")
                .first { height > 0 || it.startsWith("档位") }
            (item.int("filetype") ?: 0) to MvQualityOption(label, url)
        }
        .sortedByDescending { it.first }
        .map { it.second }
        .distinctBy { it.url }
}

/** 酷我视频索引伪 JSON → [MUSICRID 数字, mvpayinfo.vid]：严配歌名歌手时长。 */
internal fun parseKuwoMvIds(text: String, song: Song): List<String> {
    val segments = text.split("{'AARTIST':").drop(1)
    val hit = segments.firstOrNull { segment ->
        val name = kuwoMvField(segment, "SONGNAME")?.let { cleanKuwoText(it) }
        val artist = kuwoMvField(segment, "ARTIST")?.let { cleanKuwoText(it) }
        val durationSec = kuwoMvField(segment, "DURATION")?.toLongOrNull() ?: 0L
        name == song.title.trim() &&
            artist == song.artist.trim() &&
            listOf(
                song.durationMs <= 0L,
                abs(durationSec * 1000L - song.durationMs) <= 3000L,
            ).any { it }
    } ?: return emptyList()
    val rid = kuwoMvField(hit, "MUSICRID")?.removePrefix("MUSIC_")
    val vid = kuwoMvField(hit, "vid")
    return listOfNotNull(rid, vid)
        .filter { it.isNotBlank() && it != "0" }
        .distinct()
}

private fun kuwoMvField(segment: String, name: String): String? {
    val marker = "'$name':'"
    val start = segment.indexOf(marker).takeIf { it >= 0 }
        ?.plus(marker.length) ?: return null
    val close = segment.indexOf('\'', start).takeIf { it >= start } ?: return null
    return segment.substring(start, close)
}

/** 酷我 playUrl type=mv → 直链。 */
internal fun parseKuwoMvPlayUrl(root: JsonObject): String? =
    (root["data"] as? JsonObject)?.str("url")
        ?.takeIf { SourceProtocol.isValidHttpUrl(it) }

/** JOOX/汽水本歌自带 MV 字段 → 直链；没有字段如实判无。 */
internal fun parseOwnMvUrl(root: JsonObject): String? {
    val scopes = listOfNotNull(root, root["track"] as? JsonObject)
    return scopes.firstNotNullOfOrNull { scope ->
        listOf("mvUrl", "mv_url", "videoUrl", "video_url")
            .firstNotNullOfOrNull { key ->
                scope.str(key)?.takeIf { SourceProtocol.isValidHttpUrl(it) }
            } ?: (scope["mv"] as? JsonObject)?.str("url")
            ?.takeIf { SourceProtocol.isValidHttpUrl(it) }
    }
}

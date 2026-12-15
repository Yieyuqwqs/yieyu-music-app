package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.network.account.CookieHeaders
import com.yieyu.core.network.account.PlatformAccountStore
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** JOOX：旧 Web 客户端接口直连（`api.joox.com/web-fcgi-bin/`）。 */
@Singleton
class JooxSearchProvider @Inject constructor(
    client: okhttp3.OkHttpClient,
    private val json: Json,
    private val accountStore: PlatformAccountStore,
) : PlatformSearchProvider {

    private val http = PlatformHttp(client, json, accountStore)

    override val platform: MusicPlatform = MusicPlatform.JOOX

    override suspend fun search(keyword: String, page: Int, pageSize: Int): PlatformSearchPage {
        val size = pageSize.coerceIn(1, 100)
        val sin = (page.coerceAtLeast(1) - 1) * size
        val country = jooxCountry(accountStore.cookieForPurpose(
            MusicPlatform.JOOX,
            com.yieyu.core.domain.repository.CredentialPurpose.SYNC_PLAYLISTS,
        ))
        val text = http.getText(
            SensitiveStrings.jooxWebFcgiWebSearch +
                "?country=$country&lang=${jooxLang(country)}" +
                "&sin=$sin&ein=${sin + size - 1}" +
                "&search_input=${PlatformHttp.encode(keyword.trim())}",
            platform.label,
            headers = JOOX_HEADERS,
        )
        return parseJooxSearch(
            text = text,
            json = json,
            country = country,
            loggedIn = accountStore.account(MusicPlatform.JOOX).isLoggedIn,
        )
    }

    override suspend fun suggest(keyword: String): List<String> = try {
        search(keyword, page = 1, pageSize = 10).songs
            .map { it.name }.filter { it.isNotBlank() }.distinct().take(8)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        // 联想拿不到（含地区受限）就空，正式搜索会把原因如实报出来
        emptyList()
    }

    companion object {
        val JOOX_HEADERS: Map<String, String> = mapOf(
            "Referer" to SensitiveStrings.jooxOriginSlash,
            "Origin" to SensitiveStrings.jooxOrigin,
        )
    }
}

/** code=-2：服务端按 IP 判地区版权，当前出口不在服务区 */
internal const val JOOX_CODE_REGION_RESTRICTED = -2

/** 地区受限专用错误码（451），与「搜不到歌/接口挂了」区分开 */
internal const val JOOX_REGION_ERROR_CODE = 451

internal fun jooxRegionError(country: String, loggedIn: Boolean): SourceError =
    SourceError(
        JOOX_REGION_ERROR_CODE,
        "JOOX 地区受限（code=-2）：当前网络出口不在 JOOX 服务区" +
            "（country=$country" +
                loggedInSuffix(loggedIn, "，已登录", "，未登录") +
            "）。JOOX 按 IP 判地区版权，大陆网络登录也用不了；" +
            "需在港/东南亚等服务区网络下用服务区账号",
    )

/** country 取账号地区：登录 cookie 的 reg_country（两字母小写才认，
 * 防 cookie 里混入杂值拼进 URL）；没有时用 Web 客户端默认 hk。 */
internal fun jooxCountry(cookieHeader: String?): String {
    val reg = CookieHeaders.value(cookieHeader, "reg_country")
        ?.trim()?.lowercase()
    return reg?.takeIf { it.length == 2 && it.all { c -> c in 'a'..'z' } } ?: "hk"
}

internal fun jooxLang(country: String): String =
    JOOX_LANG_BY_COUNTRY[country] ?: "en"

private val JOOX_LANG_BY_COUNTRY = mapOf("hk" to "zh_TW", "tw" to "zh_TW")

/** 登录态文案后缀二选一 */
private fun loggedInSuffix(loggedIn: Boolean, yes: String, no: String): String =
    listOfNotNull(yes.takeIf { loggedIn }, no).first()

/** web_get_songinfo 地址。 */
internal fun jooxSongInfoUrl(songId: String, country: String, wmid: String?): String {
    val base = SensitiveStrings.jooxWebFcgiWebGetSonginfo +
        "?country=$country&lang=${jooxLang(country)}" +
        "&from_type=-1&channel_id=-1" +
        "&songid=${PlatformHttp.encode(songId)}" +
        "&song_id=${PlatformHttp.encode(songId)}" +
        "&_=${System.currentTimeMillis()}"
    return wmid?.takeIf { it.isNotBlank() }
        ?.let { "$base&wmid=${PlatformHttp.encode(it)}" } ?: base
}

/** 容忍单引号伪 JSON 的 JOOX 响应（字段多为 Base64/URL，无撇号风险） */
internal fun parseJooxJsonObject(text: String, json: Json): JsonObject? =
    PlatformHttp.parseJsonObject(text, json)
        ?: PlatformHttp.parseJsonObject(text.replace('\'', '"'), json)

internal fun parseJooxSearch(
    text: String,
    json: Json,
    country: String,
    loggedIn: Boolean,
): PlatformSearchPage {
    val root = parseJooxJsonObject(text, json)
        ?: throw SourceError(502, "JOOX 搜索返回的不是 JSON")
    val code = root.int("code")
    code?.takeIf { it == JOOX_CODE_REGION_RESTRICTED }
        ?.let { throw jooxRegionError(country, loggedIn) }
    val items = (root["itemlist"] as? JsonArray)
        ?.mapNotNull { it as? JsonObject }.orEmpty()
    code?.takeIf { it != 0 && items.isEmpty() }?.let {
        throw SourceError(
            502,
            "JOOX 搜索被服务端拒绝（code=$it）" + loggedInSuffix(
                loggedIn,
                "，登录可能已过期，请重新登录",
                "，可先登录服务区账号再试",
            ),
        )
    }
    val songs = items.mapNotNull { parseJooxSong(it) }.distinctBy { it.id }
    val total = root.int("sum") ?: root.int("total") ?: 0
    return PlatformSearchPage(songs, total.coerceAtLeast(0))
}

private fun parseJooxSong(item: JsonObject): PlatformSong? {
    val id = (item.str("songid") ?: item.str("song_id") ?: item.str("id"))
        ?.takeIf { it != "0" } ?: return null
    val name = jooxText(item.str("info1"))
        ?: item.str("songname") ?: item.str("name") ?: return null
    val singers = (item["singer_list"] as? JsonArray)
        ?.mapNotNull { it as? JsonObject }.orEmpty()
    val artists = singers.mapNotNull { jooxText(it.str("name")) }
        .ifEmpty { listOfNotNull(jooxText(item.str("info2")) ?: item.str("singername")) }
    val cover = listOf("album_url", "album_pic", "pic", "cover")
        .firstNotNullOfOrNull { item.str(it) }
        ?.takeIf { SourceProtocol.isValidHttpUrl(it) }
    return PlatformSong(
        id = id,
        name = name,
        artists = artists,
        album = jooxText(item.str("info3")) ?: item.str("albumname"),
        albumId = item.str("albummid")?.takeIf { it != "0" },
        artistId = singers.firstOrNull()?.str("id")?.takeIf { it != "0" },
        cover = cover?.let { SourceProtocol.toHttps(it) },
        durationMs = ((item.long("playtime") ?: 0L).coerceAtLeast(0L)) * 1000L,
    )
}

/** Base64 文本字段解码；不是合法 Base64/UTF-8 时如实返回 null，不拿乱码充数 */
internal fun jooxText(value: String?): String? {
    val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val decoded = runCatching {
        String(Base64.getDecoder().decode(raw), Charsets.UTF_8)
    }.getOrNull() ?: return null
    return decoded.trim().takeIf { it.isNotEmpty() && it.none { c -> c == '�' } }
}

/** web_get_songinfo 解析：按请求档位从高到低选服务端真给的直链，
 * 不改写文件名冒充更高码率。无直链时按登录态如实报错。 */
internal fun parseJooxSongInfo(
    text: String,
    json: Json,
    requested: AudioQuality,
    country: String,
    loggedIn: Boolean,
): ResolvedPlay {
    val root = parseJooxJsonObject(text, json)
        ?: throw SourceError(502, "JOOX 播放接口返回的不是 JSON")
    val code = root.int("code")
    code?.takeIf { it == JOOX_CODE_REGION_RESTRICTED }
        ?.let { throw jooxRegionError(country, loggedIn) }
    // 字段 → 实际档位；mp3Url/m4aUrl 是标准档，r192 不冒充 320
    val tiers = listOf(
        "flacUrl" to AudioQuality.FLAC,
        "r320Url" to AudioQuality.HIGH,
        "r192Url" to AudioQuality.STANDARD,
        "mp3Url" to AudioQuality.STANDARD,
        "m4aUrl" to AudioQuality.STANDARD,
    )
    val ceiling = maxOf(requested.ordinal, AudioQuality.STANDARD.ordinal)
    val chosen = tiers.firstOrNull { (field, quality) ->
        quality.ordinal <= ceiling &&
            root.str(field)?.let { SourceProtocol.isValidHttpUrl(it) } == true
    } ?: tiers.firstOrNull { (field, _) ->
        // 请求标准档但服务端只给高档时用高档，不为降档判失败
        root.str(field)?.let { SourceProtocol.isValidHttpUrl(it) } == true
    }
    chosen?.let { tier ->
        val url = root.str(tier.first)!!
        val https = SourceProtocol.toHttps(url)
        return ResolvedPlay(
            url = https,
            quality = tier.second,
            expiresAtMs = null,
            encrypted = false,
            fallbackUrl = url.takeIf { it != https },
        )
    }
    throw SourceError(
        403,
        when {
            code != null && code != 0 ->
                "JOOX 这首取不到直链（code=$code" +
                    loggedInSuffix(
                        loggedIn,
                        "，可能需 VIP 或登录已过期）",
                        "，请先登录服务区账号）",
                    )
            loggedIn -> "JOOX 这首取不到直链（可能需 VIP、版权地区不符或已下架）"
            else -> "JOOX 这首匿名取不到直链，请先登录服务区账号（设置→平台账号）"
        },
    )
}

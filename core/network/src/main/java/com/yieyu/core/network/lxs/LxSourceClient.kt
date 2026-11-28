package com.yieyu.core.network.lxs

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.RemoteApiSettings
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** 网关返回的一条歌曲（已按网关字段归一） */
data class LxSong(
    val id: String,
    val name: String,
    val artist: String,
    val album: String?,
    val cover: String?,
    val durationMs: Long,
)

/** 网关取流结果 */
data class LxUrlResult(
    val url: String,
    /** 实际音质（网关会因回落策略与请求档不同，必须以它为准） */
    val quality: AudioQuality,
    val expiresAtMs: Long?,
)

/** 源清单：`{"wy":["128k","320k","flac"], "kg":null, ...}` */
data class LxSourceTable(
    val version: String?,
    val sources: Map<String, List<String>>,
) {
    fun supports(code: String): Boolean = sources.containsKey(code)
}

/**
 * 取直链/搜索/歌词的端口。抽成接口是为了单测里能塞假实现（不联网）。
 */
interface LxSourceGateway {
    suspend fun sourceTable(): LxSourceTable
    suspend fun search(platform: MusicPlatform, keyword: String, page: Int, pageSize: Int): Pair<List<LxSong>, Int>
    suspend fun playUrl(platform: MusicPlatform, songId: String, quality: AudioQuality): LxUrlResult
    suspend fun lyric(platform: MusicPlatform, songId: String): String?
    suspend fun cover(platform: MusicPlatform, songId: String): String?

    /**
     * 轻量验证密钥：/api/v0/ 不需要密钥，所以拿一个必然不存在但格式合法的 id 去打 url；
     * 返回 403 才是「密钥错」，其它错误说明鉴权已经过了。
     */
    suspend fun verifyKey(): Boolean
}

/**
 * LX-Source 网关客户端。
 *
 * 和老项目（React Native 版）相比修掉的问题：
 * 1. **鉴权头**：老文档写 `X-Api-Key`/Bearer，网关实际认 `X-Request-Key`
 *    （网关 WebUI 自己就是发这个头；发错头 = 永远 403「密钥验证失败」）。
 *    这里默认 `X-Request-Key`，且**默认不把 key 拼进 URL**。
 * 2. **403 不再被当成「不是这个网关」**：直接抛 [LxError] 且 `code=403`，
 *    UI 能显示「密钥验证失败」而不是「没有可用音源」。
 * 3. **成功码缺失不算成功**：老实现把 `code == undefined` 当成功，误判空响应。
 * 4. **错误占位音频**：`data` 里出现 `error.mp3` 一律判失败（否则「点了不出声」）。
 * 5. **`ext.expi` 是秒**，这里统一换算成毫秒给上层。
 * 6. **地址归一**：用户不用填尾斜杠、也不用管粘进来的是不是带 `/api/v0`。
 */
@Singleton
class LxSourceClient @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val settings: RemoteApiSettings,
) : LxSourceGateway {

    private var cachedTable: LxSourceTable? = null
    private var cachedTableAtMs = 0L

    // ---------------------------------------------------------------- 源清单

    override suspend fun sourceTable(): LxSourceTable {
        val now = System.currentTimeMillis()
        cachedTable?.let { if (now - cachedTableAtMs < TABLE_TTL_MS) return it }
        // /api/v0/ 不带 code 字段，走「只看鉴权」的宽松模式
        val body = get(LxProtocol.v0(baseUrl(), "/"), requireEnvelope = false)
        val sourceObj = body["source"] as? JsonObject
            ?: throw LxError(500, "这个地址不像 LX-Source 网关：/api/v0/ 没有 source 字段")
        val sources = buildMap {
            for ((code, value) in sourceObj) {
                val list = (value as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                if (!list.isNullOrEmpty()) put(code, list)
            }
        }
        val table = LxSourceTable(
            version = (body["version"] as? JsonPrimitive)?.contentOrNull,
            sources = sources,
        )
        cachedTable = table
        cachedTableAtMs = now
        return table
    }

    // ---------------------------------------------------------------- 搜索

    override suspend fun search(
        platform: MusicPlatform,
        keyword: String,
        page: Int,
        pageSize: Int,
    ): Pair<List<LxSong>, Int> {
        val code = LxProtocol.sourceOf(platform)
            ?: throw LxError(400, LxProtocol.unsupportedPlatformMessage(platform))
        val table = runCatching { sourceTable() }.getOrNull()
        if (table != null && !table.supports(code)) {
            throw LxError(400, "${platform.label} 在这个网关上没有配置音源（网关版本 ${table.version ?: "?"}）")
        }

        val pg = page.coerceAtLeast(1)
        val sz = pageSize.coerceIn(1, 50)
        // 查询串形式对含空格/斜杠的关键字更稳；失败再退回路径形式（老版本只认路径形式）
        val queryUrl = LxProtocol.v1(
            baseUrl(),
            "/search?pt=$code&t=so&q=${encode(keyword)}&pg=$pg&sz=$sz",
        )
        val body = try {
            get(queryUrl)
        } catch (e: LxError) {
            if (!e.isNotFound) throw e
            get(LxProtocol.v1(baseUrl(), "/search/$code/so/${encode(keyword)}?pg=$pg&sz=$sz"))
        }

        val data = body["data"] as? JsonObject ?: throw LxError(502, "搜索返回里没有 data")
        val items = data["items"] as? JsonArray ?: JsonArray(emptyList())
        val total = (data["total"] as? JsonPrimitive)?.longOrNull?.toInt() ?: items.size
        return items.mapNotNull { toSong(it) } to total
    }

    // ---------------------------------------------------------------- 取流

    override suspend fun playUrl(
        platform: MusicPlatform,
        songId: String,
        quality: AudioQuality,
    ): LxUrlResult {
        val code = LxProtocol.sourceOf(platform)
            ?: throw LxError(400, LxProtocol.unsupportedPlatformMessage(platform))

        var lastError: LxError? = null
        for (target in quality.lxFaLadder) {
            try {
                val body = get(
                    LxProtocol.v0(
                        baseUrl(),
                        "/url/$code/${encode(songId)}/$target",
                    ),
                )
                return parseUrl(body, quality)
            } catch (e: LxError) {
                // 密钥错/找不到歌：再降档也没意义
                if (e.isUnauthorized || e.isNotFound) throw e
                lastError = e
            }
        }
        throw lastError ?: LxError(502, "取流失败")
    }

    // ---------------------------------------------------------------- 歌词 / 封面

    override suspend fun lyric(platform: MusicPlatform, songId: String): String? {
        val code = LxProtocol.sourceOf(platform) ?: return null
        // 末尾斜杠不能省（不带会 301）
        val body = get(LxProtocol.v0(baseUrl(), "/lrc/$code/${encode(songId)}/"))
        val data = body["data"]
        return when (data) {
            is JsonPrimitive -> data.contentOrNull?.takeIf { it.isNotBlank() }
            is JsonObject -> (data["lyric"] as? JsonPrimitive)?.contentOrNull
                ?: (data["lrc"] as? JsonPrimitive)?.contentOrNull
            else -> null
        }
    }

    override suspend fun cover(platform: MusicPlatform, songId: String): String? {
        val code = LxProtocol.sourceOf(platform) ?: return null
        val body = get(LxProtocol.v0(baseUrl(), "/pic/$code/${encode(songId)}/m"))
        return (body["data"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.startsWith("http", ignoreCase = true) }
    }

    override suspend fun verifyKey(): Boolean {
        val code = LxProtocol.sourceOf(MusicPlatform.NETEASE) ?: return false
        return try {
            get(LxProtocol.v0(baseUrl(), "/url/$code/0/128k"))
            true
        } catch (e: LxError) {
            !e.isUnauthorized
        }
    }

    // ---------------------------------------------------------------- 内部

    private fun baseUrl(): String {
        val normalized = LxProtocol.normalizeBase(settings.baseUrl())
        if (normalized.isBlank()) throw LxError(400, "还没配置网关地址：到「设置」填 BASE_URL（例 http://127.0.0.1:1101）")
        return normalized
    }

    /** GET 一个信封接口，返回整个 body；失败抛 [LxError] */
    private suspend fun get(url: String, requireEnvelope: Boolean = true): JsonObject {
        // 地址非法时 OkHttp 抛的是 IllegalArgumentException（不是 IOException），这里统一成 LxError
        val request = try {
            Request.Builder()
                .url(withKey(url))
                .header("Accept", "application/json")
                .apply {
                    val key = settings.apiKey().trim()
                    if (key.isNotEmpty() && !settings.keyInQuery()) {
                        header(settings.keyHeader().ifBlank { DEFAULT_KEY_HEADER }, key)
                    }
                }
                .get()
                .build()
        } catch (e: IllegalArgumentException) {
            throw LxError(400, "网关地址不合法：" + settings.baseUrl())
        }

        val text = withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    // 网关鉴权失败时 HTTP 就是 403，且 body 里还有 msg，优先用 body 的
                    if (body.isNotBlank()) body else throw LxError(response.code, httpMessage(response.code))
                }
            } catch (e: IOException) {
                throw LxError(503, "连不上网关：${e.message ?: "网络错误"}")
            }
        }

        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: throw LxError(502, "网关返回的不是 JSON（可能地址填错或被反代改写）")

        val code = (root["code"] as? JsonPrimitive)?.let { it.contentOrNull?.toIntOrNull() ?: it.booleanOrNull?.let { b -> if (b) 0 else 1 } }
        val msg = (root["msg"] as? JsonPrimitive)?.contentOrNull
            ?: (root["message"] as? JsonPrimitive)?.contentOrNull

        if (code == LxProtocol.CODE_UNAUTHORIZED || (msg?.contains("密钥") == true)) {
            throw LxError(LxProtocol.CODE_UNAUTHORIZED, msg ?: "密钥验证失败：检查设置页的 API Key（请求头 X-Request-Key）")
        }
        if (!requireEnvelope) return root
        if (!LxProtocol.isSuccess(code)) {
            throw LxError(code ?: 502, msg ?: "网关返回 code=$code")
        }
        return root
    }

    private fun withKey(url: String): String {
        val key = settings.apiKey().trim()
        if (key.isEmpty() || !settings.keyInQuery()) return url
        val separator = if (url.contains('?')) "&" else "?"
        return "$url$separator" + "key=" + encode(key)
    }

    private fun parseUrl(body: JsonObject, requested: AudioQuality): LxUrlResult {
        val data = body["data"]
        val url = when (data) {
            is JsonPrimitive -> data.contentOrNull
            is JsonObject -> (data["url"] as? JsonPrimitive)?.contentOrNull
            else -> null
        }
        if (LxProtocol.isErrorPlaceholder(url)) {
            throw LxError(2, "网关返回的是错误占位音频（这首没有可用直链）")
        }
        val ext = body["ext"] as? JsonObject
        val qual = (ext?.get("qual") as? JsonPrimitive)?.contentOrNull
        val expiSeconds = (ext?.get("expi") as? JsonPrimitive)?.longOrNull
        return LxUrlResult(
            url = url!!,
            quality = LxProtocol.qualityOf(qual, requested),
            // 网关给的是 **秒**；不换算的话下游按毫秒比较会立刻判定过期
            expiresAtMs = expiSeconds?.takeIf { it > 0 }?.times(1000L),
        )
    }

    private fun toSong(element: JsonElement): LxSong? {
        val item = element as? JsonObject ?: return null
        // 网关字段是网易云形态：{m,id,name,ar:[{name}],al:{name,picUrl},dt}；老版本可能是 singer/interval
        val id = item.str("m") ?: item.str("id") ?: item.str("songmid") ?: item.str("mid") ?: return null
        val name = item.str("name") ?: item.str("title") ?: item.str("songName") ?: return null
        val artist = item.str("singer")
            ?: item.str("artist")
            ?: item.joinNames("ar")
            ?: item.joinNames("singers")
            ?: item.joinNames("artists")
            ?: ""
        val albumObj = item["al"] ?: item["album"]
        val album = when (albumObj) {
            is JsonObject -> (albumObj["name"] as? JsonPrimitive)?.contentOrNull
            is JsonPrimitive -> albumObj.contentOrNull
            else -> item.str("albumName")
        }
        val cover = when (albumObj) {
            is JsonObject -> (albumObj["picUrl"] as? JsonPrimitive)?.contentOrNull
                ?: (albumObj["pic_url"] as? JsonPrimitive)?.contentOrNull
            else -> null
        } ?: item.str("pic") ?: item.str("picUrl") ?: item.str("img") ?: item.str("cover")

        val rawDuration = (item["dt"] as? JsonPrimitive)?.longOrNull
            ?: (item["duration"] as? JsonPrimitive)?.longOrNull
            ?: (item["interval"] as? JsonPrimitive)?.contentOrNull?.let { parseInterval(it) }
            ?: 0L
        val durationMs = when {
            rawDuration <= 0L -> 0L
            // dt 是毫秒；其它实现可能给秒
            rawDuration < 10_000L -> rawDuration * 1000L
            else -> rawDuration
        }
        return LxSong(id = id, name = name, artist = artist, album = album, cover = cover, durationMs = durationMs)
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.joinNames(key: String): String? {
        val array = this[key] as? JsonArray ?: return null
        val names = array.mapNotNull { element ->
            when (element) {
                is JsonObject -> (element["name"] as? JsonPrimitive)?.contentOrNull
                is JsonPrimitive -> element.contentOrNull
                else -> null
            }
        }.filter { it.isNotBlank() }
        return names.takeIf { it.isNotEmpty() }?.joinToString("/")
    }

    /** "04:03" → 243000 */
    private fun parseInterval(text: String): Long? {
        val parts = text.split(':')
        if (parts.size != 2) return null
        val minute = parts[0].toLongOrNull() ?: return null
        val second = parts[1].toLongOrNull() ?: return null
        return (minute * 60 + second) * 1000L
    }

    private fun httpMessage(code: Int): String = when (code) {
        401, 403 -> "密钥验证失败：检查设置页的 API Key（请求头 X-Request-Key）"
        404 -> "网关没有这个接口：确认地址是 LX-Source 网关根地址"
        else -> "网关 HTTP $code"
    }

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private companion object {
        const val DEFAULT_KEY_HEADER = "X-Request-Key"
        const val TABLE_TTL_MS = 5 * 60 * 1000L
    }
}

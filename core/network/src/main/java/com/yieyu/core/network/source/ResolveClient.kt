package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.network.config.RemoteConfigRepository
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** 解析服务类型 */
enum class ResolveKind(val label: String) {
    IKUN("IKUN 解析服务"),
    LX_SOURCE("LX-Source 网关"),
}

/** 探测结果（设置页「测试连接」用） */
data class ResolveProbe(
    val kind: ResolveKind?,
    val detail: String,
    val message: String,
)

/** 解析出的播放源 */
data class ResolvedPlay(
    val url: String,
    /** 解析服务回报的**实际**音质 */
    val quality: AudioQuality,
    val expiresAtMs: Long?,
    /** 直链是否需要 ekey 解密（IKUN 部分平台会返回非空 ekey） */
    val encrypted: Boolean,
)

/**
 * 「id → 直链」的客户端。**只做解析，不做搜索**。
 *
 * 自动识别两种后端（结果按 base+key 缓存 5 分钟）：
 * 1. IKUN 系：`POST {base}/app/getUrl {platform,musicId,quality,authst}`
 * 2. LX-Source：`GET {base}/api/v0/url/{pt}/{id}/{quality}`（`X-Request-Key` 或 `?key=`）
 */
@Singleton
class ResolveClient @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val settings: RemoteApiSettings,
    private val remoteConfig: RemoteConfigRepository,
) {

    private var cachedKind: ResolveKind? = null
    private var cachedSig: String? = null

    // ---------------------------------------------------------------- 探测

    suspend fun probe(): ResolveProbe {
        val base = baseUrlOrThrow()
        return try {
            val kind = detect()
            // 拿一首真实存在的网易云歌探一下，顺带验证「能出直链」
            val resolved = resolve(MusicPlatform.NETEASE, PROBE_SONG_ID, AudioQuality.HIGH)
            ResolveProbe(
                kind = kind,
                detail = "${kind.label} · 实测 ${resolved.quality.name.lowercase()}",
                message = "✓ 解析服务可用（${kind.label}）",
            )
        } catch (e: SourceError) {
            ResolveProbe(null, base, "✗ 解析服务不可用：${e.message}")
        } catch (e: Exception) {
            ResolveProbe(null, base, "✗ 解析服务不可用：${e.message ?: "未知错误"}")
        }
    }

    // ---------------------------------------------------------------- 解析

    suspend fun resolve(
        platform: MusicPlatform,
        songId: String,
        quality: AudioQuality,
    ): ResolvedPlay {
        val kind = detect()
        return when (kind) {
            ResolveKind.IKUN -> resolveByIkun(platform, songId, quality)
            ResolveKind.LX_SOURCE -> resolveByLxSource(platform, songId, quality)
        }
    }

    private suspend fun resolveByIkun(
        platform: MusicPlatform,
        songId: String,
        quality: AudioQuality,
    ): ResolvedPlay {
        val platformCode = SourceProtocol.ikunPlatformOf(platform)
            ?: throw SourceError(400, "${platform.label} 不在解析服务支持的平台里")
        var lastError: SourceError? = null
        for (word in quality.downgradeLadder) {
            try {
                return requestIkun(platformCode, songId, word, quality)
            } catch (e: SourceError) {
                // 鉴权/参数错误再降档也没用
                if (e.isUnauthorized || e.code == 400) throw e
                lastError = e
            }
        }
        throw lastError ?: SourceError(502, "解析失败")
    }

    private suspend fun requestIkun(
        platformCode: String,
        songId: String,
        qualityWord: String,
        requested: AudioQuality,
    ): ResolvedPlay {
        val payload = buildJsonObject {
            put("platform", platformCode)
            put("musicId", songId)
            put("quality", qualityWord)
            put("authst", apiKey())
        }
        val body = postJson(SourceProtocol.ikunUrl(baseUrlOrThrow()), payload.toString())
        val code = body.int("code")
        if (!SourceProtocol.isSuccess(code)) {
            val message = body.str("message") ?: body.str("msg") ?: "解析服务返回 code=$code"
            val short = message.lineSequence().first().take(120)
            throw SourceError(if (code == null) 502 else normalizeCode(code), short)
        }
        val url = body.str("url")
        if (SourceProtocol.isErrorPlaceholder(url)) {
            throw SourceError(502, "解析服务返回的是错误占位音频（这首/这档没有可用直链）")
        }
        val ekey = body.str("ekey")
        val ttlSeconds = body.long("_cacheTTL")
        return ResolvedPlay(
            url = SourceProtocol.toHttps(url!!),
            quality = SourceProtocol.qualityOf(body.str("quality") ?: qualityWord, requested),
            expiresAtMs = ttlSeconds?.takeIf { it > 0 }?.times(1000L)?.plus(System.currentTimeMillis()),
            encrypted = !ekey.isNullOrBlank(),
        )
    }

    private suspend fun resolveByLxSource(
        platform: MusicPlatform,
        songId: String,
        quality: AudioQuality,
    ): ResolvedPlay {
        val code = SourceProtocol.lxPlatformOf(platform)
            ?: throw SourceError(400, "${platform.label} 不在网关支持的平台里")
        val base = baseUrlOrThrow()
        val key = apiKey()
        var lastError: SourceError? = null
        for (word in quality.downgradeLadder) {
            try {
                val body = getJson(SourceProtocol.lxUrl(base, "/url/$code/${encode(songId)}/$word"))
                val code2 = body.int("code")
                if (!SourceProtocol.isSuccess(code2)) {
                    throw SourceError(if (code2 == null) 502 else normalizeCode(code2), body.str("msg") ?: "网关返回 code=$code2")
                }
                val data = body["data"]
                val url = when (data) {
                    is JsonPrimitive -> data.contentOrNull
                    is JsonObject -> (data["url"] as? JsonPrimitive)?.contentOrNull
                    else -> null
                }
                if (SourceProtocol.isErrorPlaceholder(url)) {
                    throw SourceError(2, "网关返回的是错误占位音频")
                }
                val ext = body["ext"] as? JsonObject
                val qual = (ext?.get("qual") as? JsonPrimitive)?.contentOrNull
                val expi = (ext?.get("expi") as? JsonPrimitive)?.longOrNull
                return ResolvedPlay(
                    url = SourceProtocol.toHttps(url!!),
                    quality = SourceProtocol.qualityOf(qual, quality),
                    // 网关给的是秒
                    expiresAtMs = expi?.takeIf { it > 0 }?.times(1000L),
                    encrypted = false,
                )
            } catch (e: SourceError) {
                if (e.isUnauthorized) throw e
                lastError = e
            }
        }
        throw lastError ?: SourceError(502, "网关解析失败")
    }

    // ---------------------------------------------------------------- 识别

    private suspend fun detect(): ResolveKind {
        val base = baseUrlOrThrow()
        val signature = base + "|" + apiKey()
        cachedSig?.let { if (it == signature) cachedKind?.let { kind -> return kind } }

        // 1) 先试 IKUN：给它一个必然解析不出来的 id，看它是不是返回自家的 JSON 信封
        val ikunBody = runCatching {
            postJson(
                SourceProtocol.ikunUrl(base),
                buildJsonObject {
                    put("platform", "wyy")
                    put("musicId", "0")
                    put("quality", "128k")
                    put("authst", apiKey())
                }.toString(),
            )
        }.getOrNull()
        if (ikunBody != null && (ikunBody["code"] != null || ikunBody["message"] != null)) {
            cachedKind = ResolveKind.IKUN
            cachedSig = signature
            return ResolveKind.IKUN
        }

        // 2) 再试 LX-Source 的源清单
        val lxBody = runCatching { getJson(SourceProtocol.lxUrl(base, "/")) }.getOrNull()
        if (lxBody != null && lxBody["source"] is JsonObject) {
            cachedKind = ResolveKind.LX_SOURCE
            cachedSig = signature
            return ResolveKind.LX_SOURCE
        }
        throw SourceError(400, "这个地址既不是 IKUN 解析服务，也不是 LX-Source 网关")
    }

    // ---------------------------------------------------------------- HTTP

    private fun baseUrlOrThrow(): String {
        // 热更新：远程配置里的地址优先（改 remote/config.json 就能换解析服务，不用发版）
        val configured = remoteConfig.baseUrlOverride() ?: settings.baseUrl()
        val base = SourceProtocol.normalizeBase(configured)
        if (base.isBlank()) {
            throw SourceError(400, "还没填解析服务地址：到「设置」填 BASE_URL（例 https://c.wwwweb.top）")
        }
        return base
    }

    private suspend fun postJson(url: String, body: String): JsonObject {
        val request = try {
            Request.Builder()
                .url(withKey(url))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
        } catch (e: IllegalArgumentException) {
            throw SourceError(400, "解析服务地址不合法")
        }
        return execute(request, "POST")
    }

    private suspend fun getJson(url: String): JsonObject {
        val request = try {
            Request.Builder()
                .url(withKey(url))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .apply {
                    val key = apiKey()
                    if (key.isNotEmpty() && !settings.keyInQuery()) {
                        header(settings.keyHeader().ifBlank { DEFAULT_KEY_HEADER }, key)
                    }
                }
                .get()
                .build()
        } catch (e: IllegalArgumentException) {
            throw SourceError(400, "解析服务地址不合法")
        }
        return execute(request, "GET")
    }

    private suspend fun execute(request: Request, method: String): JsonObject {
        val text = withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (body.isBlank()) {
                        throw SourceError(response.code, "解析服务 HTTP ${response.code}（响应为空）")
                    }
                    body
                }
            } catch (e: IOException) {
                throw SourceError(503, "连不上解析服务：${e.message ?: "网络错误"}")
            }
        }
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: throw SourceError(502, "解析服务返回的不是 JSON（地址填错或被反代改写）")
        val msg = root.str("message") ?: root.str("msg")
        if (root.int("code") == SourceProtocol.CODE_UNAUTHORIZED || msg?.contains("密钥") == true ||
            msg?.contains("卡密") == true
        ) {
            throw SourceError(SourceProtocol.CODE_UNAUTHORIZED, msg ?: "密钥/卡密无效")
        }
        return root
    }

    private fun apiKey(): String = (remoteConfig.apiKeyOverride() ?: settings.apiKey()).trim()

    private fun withKey(url: String): String {
        val key = apiKey()
        if (key.isEmpty() || !settings.keyInQuery()) return url
        val separator = if (url.contains('?')) "&" else "?"
        return "$url$separator" + "key=" + encode(key)
    }

    private fun normalizeCode(code: Int): Int = if (code in 100..599) code else 502

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private companion object {
        const val PROBE_SONG_ID = "1431292823"
        const val DEFAULT_KEY_HEADER = "X-Request-Key"
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Mobile Safari/537.36"
    }
}

internal fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

internal fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

internal fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

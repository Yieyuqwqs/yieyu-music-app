package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.repository.normalizeMusicId
import com.yieyu.core.domain.util.HttpDefaults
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
    /**
     * toHttps 升级前的原始 http 地址（没升级过则为 null）。
     * https 那条拉不动时，调用方可在用户已允许明文的前提下回退它——
     * 是否允许由 CleartextGuard 决定，这里不擅自降级。
     */
    val fallbackUrl: String? = null,
)

/**
 * 「id → 直链」的客户端。**只做解析，不做搜索**。
 *
 * 自动识别两种后端（结果按 base+key 缓存 5 分钟）：
 * 1. IKUN 系：`POST {base}/app/getUrl {platform,musicId,quality,authst}`，
 *    其中 authst 是协议字段、值就是用户配置的 API_KEY（没有单独的凭据概念）
 * 2. LX-Source：`GET {base}/api/v0/url/{pt}/{id}/{quality}`（`X-Request-Key` 或 `?key=`）
 */
@Singleton
class ResolveClient @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val settings: RemoteApiSettings,
    private val remoteConfig: RemoteConfigRepository,
) {

    // 探测缓存：签名只存哈希（不把密钥明文留在内存里），5 分钟过期。
    // 以前只有签名没有时间戳，服务端换了类型也要等改设置才重新探测。
    private val detectLock = Any()
    private var cachedKind: ResolveKind? = null
    private var cachedSigHash: Int = 0
    private var cachedAtMs: Long = 0L

    // ---------------------------------------------------------------- 探测

    /**
     * 直链连通性自检：只拉前 1KB，确认真能出 200/206 且真有数据。
     *
     * 为什么需要它：取链成功 ≠ 能放。实践里最常见的是「解析服务给了地址，但那台 CDN
     * 对本机网络不可达 / 被防盗链挡了」，此时播放器只会报一句笼统的解码错误。
     * 把这一步单独做出来，用户在设置页点一次就知道断在哪一层。
     */
    suspend fun probeStream(url: String): String {
        if (!SourceProtocol.isValidHttpUrl(url)) return "✗ 没有可测的直链（地址为空或不是 http/https）"
        val request = try {
            Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Range", "bytes=0-1023")
                .get()
                .build()
        } catch (e: IllegalArgumentException) {
            return "✗ 直链地址非法"
        }
        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    val type = response.header("Content-Type").orEmpty()
                    // 只读前 1KB：服务端不认 Range 时回的是整首歌，bytes() 会把几十 MB 全吞进内存
                    val buffer = okio.Buffer()
                    val read = response.body?.source()?.read(buffer, PROBE_BYTES) ?: -1L
                    val bytes = if (read < 0L) 0 else read.toInt()
                    if ((response.code == 200 || response.code == 206) && bytes > 0) {
                        "✓ 直链可播（${response.code} · $type · ${bytes}B）"
                    } else {
                        "✗ 直链不可播：HTTP ${response.code}"
                    }
                }
            } catch (e: IOException) {
                "✗ 直链拉不动：${e.message ?: "网络错误"}"
            } catch (e: Exception) {
                "✗ 直链检测异常：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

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
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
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

        // 不同平台的"id"不是同一种东西：QQ 是 songmid（大小写敏感）、酷狗是小写 hash。
        // 发错形态服务端只会回 404/空 url，看起来像"这首歌没版权"，极难查。
        val musicId = platform.normalizeMusicId(songId)
        if (musicId.isEmpty()) throw SourceError(400, "这首歌没有可用的 ${platform.label} id")

        var lastError: SourceError? = null
        // 先记下「能出链但是加密的」那一档：等所有档位都试完还没明文，再拿它兜底
        var encryptedFallback: ResolvedPlay? = null

        for (tier in SourceProtocol.ladder(quality, remoteConfig.minQuality())) {
            try {
                val resolved = requestIkun(platformCode, musicId, tier.qualityWord, tier)
                if (resolved.encrypted) {
                    if (encryptedFallback == null) encryptedFallback = resolved
                    // 这一档是加密直链，继续往低档找**明文**那一档（很多平台只有顶档带 ekey）
                    continue
                }
                return resolved
            } catch (e: SourceError) {
                // 鉴权/参数错误再降档也没用
                if (e.isUnauthorized || e.code == 400) throw e
                lastError = e
            }
        }
        // 全程只有加密档：交出去让播放器先试播，真不行再报「需要解密」
        encryptedFallback?.let { return it }
        throw lastError ?: SourceError(502, "解析失败")
    }

    private suspend fun requestIkun(
        platformCode: String,
        musicId: String,
        qualityWord: String,
        requested: AudioQuality,
    ): ResolvedPlay {
        val payload = buildJsonObject {
            put("platform", platformCode)
            put("musicId", musicId)
            put("quality", qualityWord)
            // 协议兼容字段：IKUN 系服务靠它认 API_KEY，删掉会让配了密钥的用户被拒。
            // 值就是 API_KEY 本身（远程下发优先），没配就是空串——实测默认服务空串/缺失都放行。
            put("authst", apiKey())
        }
        val body = postJson(SourceProtocol.ikunUrl(baseUrlOrThrow()), payload.toString())
        val code = body.int("code")
        if (!SourceProtocol.isSuccess(code)) {
            val message = body.str("message") ?: body.str("msg") ?: "解析服务返回 code=$code"
            val short = message.lineSequence().first().take(160)
            throw SourceError(if (code == null) 502 else normalizeCode(code), short)
        }
        val url = body.str("url")
        if (SourceProtocol.isErrorPlaceholder(url) || !SourceProtocol.isValidHttpUrl(url)) {
            throw SourceError(502, "解析服务返回的是错误占位音频（这首/这档没有可用直链）")
        }
        val ekey = body.str("ekey")
        val https = SourceProtocol.toHttps(url!!)
        return ResolvedPlay(
            url = https,
            // 服务端没回报音质时以**这一档**为准，不是最初请求的那档——
            // 降档成功却报请求音质，就是把 128k 说成 FLAC。
            quality = SourceProtocol.qualityOf(body.str("quality") ?: qualityWord, requested),
            expiresAtMs = SourceProtocol.expiresAtFromTtlSeconds(
                body.long("_cacheTTL"),
                System.currentTimeMillis(),
            ),
            encrypted = SourceProtocol.hasEkey(ekey),
            fallbackUrl = url.takeIf { it != https },
        )
    }

    private suspend fun resolveByLxSource(
        platform: MusicPlatform,
        songId: String,
        quality: AudioQuality,
    ): ResolvedPlay {
        val code = SourceProtocol.lxPlatformOf(platform)
            ?: throw SourceError(400, "${platform.label} 不在网关支持的平台里")
        // 网关同样按平台认 id 形态
        val id = platform.normalizeMusicId(songId)
        if (id.isEmpty()) throw SourceError(400, "这首歌没有可用的 ${platform.label} id")
        val base = baseUrlOrThrow()
        var lastError: SourceError? = null
        for (tier in SourceProtocol.ladder(quality, remoteConfig.minQuality())) {
            val word = tier.qualityWord
            try {
                val body = getJson(SourceProtocol.lxUrl(base, "/url/$code/${encode(id)}/$word"))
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
                if (SourceProtocol.isErrorPlaceholder(url) || !SourceProtocol.isValidHttpUrl(url)) {
                    throw SourceError(502, "网关返回的是错误占位音频")
                }
                val ext = body["ext"] as? JsonObject
                val qual = (ext?.get("qual") as? JsonPrimitive)?.contentOrNull
                val expi = (ext?.get("expi") as? JsonPrimitive)?.longOrNull
                val https = SourceProtocol.toHttps(url!!)
                return ResolvedPlay(
                    url = https,
                    // 没回报实际音质时以这一档为准（同 IKUN 的理由）
                    quality = SourceProtocol.qualityOf(qual ?: word, tier),
                    expiresAtMs = SourceProtocol.expiresAtFromExpi(expi, System.currentTimeMillis()),
                    encrypted = false,
                    fallbackUrl = url.takeIf { it != https },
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
        val sigHash = (base + "|" + apiKey()).hashCode()
        synchronized(detectLock) {
            val kind = cachedKind
            if (kind != null && cachedSigHash == sigHash &&
                System.currentTimeMillis() - cachedAtMs < DETECT_TTL_MS
            ) {
                return kind
            }
        }

        // 1) 先试 IKUN：给它一个必然解析不出来的 id，看它是不是返回自家的 JSON 信封。
        // 判定要严：LX 网关对未知路径也回带 code 的 JSON，只看 code 会把网关误判成 IKUN。
        // IKUN 信封的特征是 message/url/ekey 字段（LX 用 msg/data/ext）。
        val ikunBody = try {
            postJson(
                SourceProtocol.ikunUrl(base),
                buildJsonObject {
                    put("platform", "wyy")
                    put("musicId", "0")
                    put("quality", "128k")
                    // 与正式请求同一形态，避免探测被鉴权挡下误判服务类型
                    put("authst", apiKey())
                }.toString(),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (ikunBody != null && ikunBody["source"] !is JsonObject &&
            (ikunBody["message"] != null || ikunBody["url"] != null || ikunBody["ekey"] != null)
        ) {
            rememberKind(ResolveKind.IKUN, sigHash)
            return ResolveKind.IKUN
        }

        // 2) 再试 LX-Source 的源清单
        val lxBody = try {
            getJson(SourceProtocol.lxUrl(base, "/"))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (lxBody != null && lxBody["source"] is JsonObject) {
            rememberKind(ResolveKind.LX_SOURCE, sigHash)
            return ResolveKind.LX_SOURCE
        }
        throw SourceError(400, "这个地址既不是 IKUN 解析服务，也不是 LX-Source 网关")
    }

    private fun rememberKind(kind: ResolveKind, sigHash: Int) {
        synchronized(detectLock) {
            cachedKind = kind
            cachedSigHash = sigHash
            cachedAtMs = System.currentTimeMillis()
        }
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
                // POST 是 IKUN：凭据在 body 里，绝不把网关密钥再塞进 query（会进日志/历史）
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", HttpDefaults.MIME_APPLICATION_JSON)
                .post(body.toRequestBody(HttpDefaults.MIME_APPLICATION_JSON.toMediaType()))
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
                .header("Accept", HttpDefaults.MIME_APPLICATION_JSON)
                .apply {
                    val key = apiKey()
                    if (key.isNotEmpty() && !settings.keyInQuery()) {
                        header(settings.keyHeader().ifBlank { RemoteApiSettings.DEFAULT_KEY_HEADER }, key)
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
                    // 限长读：解析响应就是一小段 JSON，超限的一律当坏响应，
                    // 不能让一台坏服务用几百 MB 把内存顶爆。
                    val source = response.body?.source()
                    val buffer = okio.Buffer()
                    var total = 0L
                    if (source != null) {
                        while (true) {
                            val read = source.read(buffer, READ_CHUNK)
                            if (read == -1L) break
                            total += read
                            if (total > MAX_RESPONSE_BYTES) {
                                throw SourceError(502, "解析服务响应过大（超过 ${MAX_RESPONSE_BYTES / 1024}KB）")
                            }
                        }
                    }
                    val body = buffer.readUtf8()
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
        val code = root.int("code")
        // 只在「确实失败」时才按鉴权错误处理，避免成功响应里带鉴权字样被误杀。
        val failed = code != null && !SourceProtocol.isSuccess(code)
        val authFailed = code == SourceProtocol.CODE_UNAUTHORIZED || code == 401 ||
            (failed && root.bool("valid") != true &&
                msg?.contains("密钥") == true)
        if (authFailed) {
            throw SourceError(SourceProtocol.CODE_UNAUTHORIZED, msg ?: "解析服务拒绝了请求（鉴权失败）")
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
        const val DETECT_TTL_MS = 5 * 60 * 1000L
        const val PROBE_BYTES = 1024L
        const val READ_CHUNK = 16L * 1024
        const val MAX_RESPONSE_BYTES = 256L * 1024
        val USER_AGENT: String = com.yieyu.core.domain.util.HttpDefaults.USER_AGENT
    }
}

internal fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

internal fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.let { it.toIntOrNull() ?: it.toDoubleOrNull()?.toInt() }

internal fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.let { it.toLongOrNull() ?: it.toDoubleOrNull()?.toLong() }

/** JSON 里 `valid` 既可能是 true 也可能是 "true"，两种都认 */
internal fun JsonObject.bool(key: String): Boolean? =
    when ((this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()) {
        "true", "1" -> true
        "false", "0" -> false
        else -> null
    }

package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.repository.normalizeMusicId
import com.yieyu.core.domain.util.HttpDefaults
import com.yieyu.core.domain.util.SensitiveStrings
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** 解析出的播放源 */
data class ResolvedPlay(
    val url: String,
    /** 解析服务回报的**实际**音质 */
    val quality: AudioQuality,
    val expiresAtMs: Long?,
    /** 直链是否需要 ekey 解密（自定义源等通道会返回非空 ekey） */
    val encrypted: Boolean,
    /** toHttps 升级前的原始 http 地址（没升级过则为 null）。https 那条拉不动时，
     * 调用方可在用户已允许明文的前提下回退它——是否允许由 CleartextGuard 决定，这里不擅自降级。 */
    val fallbackUrl: String? = null,
    /** 同流备用 CDN 直链（哔哩 dash backupUrl 首条），主链失败自动切；与明文回退 fallbackUrl 区分 */
    val backupUrl: String? = null,
    /** 直链需要的请求头（如哔哩 dash 音频流的 Referer，缺了 CDN 回 403） */
    val headers: Map<String, String> = emptyMap(),
    /** 原样回报的 ekey（不规范化/不解析/不按平台分支）；只透传，不落盘不进日志 */
    val ekey: String? = null,
    /** LX ext.qual=temp 的试听链；梯子只作最后兜底 */
    val trial: Boolean = false,
)

/** 夜雨解析「id → 直链」：默认北京自有解析第一、金标网关兜底，亲手自定义只走自定义。 */
@Singleton
class ResolveClient @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val settings: RemoteApiSettings,
) {
    // ---------------------------------------------------------------- 自检

    /** 直链连通性自检：只拉前 1KB，确认真能出 200/206 且真有数据。为什么需要它：取链成功 ≠ 能放。 */
    suspend fun probeStream(url: String): String {
        val validUrl = url.takeIf { SourceProtocol.isValidHttpUrl(it) }
            ?: return "✗ 没有可测的直链（地址为空或不是 http/https）"
        val request = try {
            Request.Builder()
                .url(validUrl)
                .header("User-Agent", USER_AGENT)
                .header("Range", "bytes=0-1023")
                .get()
                .build()
        } catch (e: IllegalArgumentException) {
            return "✗ 直链地址非法"
        }
        return withContext(Dispatchers.IO) {
            try {
                client.newBuilder()
                    .callTimeout(CALL_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .build().newCall(request).execute().use { response ->
                    val type = response.header("Content-Type").orEmpty()
                    // 只读前 1KB：服务端不认 Range 时回的是整首歌，bytes() 会把几十 MB 全吞进内存
                    val buffer = okio.Buffer()
                    val read = response.body?.source()?.read(buffer, PROBE_BYTES) ?: -1L
                    val bytes = read.coerceAtLeast(0L).toInt()
                    "✓ 直链可播（${response.code} · $type · ${bytes}B）"
                        .takeIf {
                            response.code in setOf(200, 206) && bytes > 0
                        } ?: "✗ 直链不可播：HTTP ${response.code}"
                }
            } catch (e: IOException) {
                "✗ 直链拉不动：${e.message ?: "网络错误"}"
            } catch (e: Exception) {
                "✗ 直链检测异常：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    // ---------------------------------------------------------------- 解析

    suspend fun resolve(
        platform: MusicPlatform,
        songId: String,
        quality: AudioQuality,
        title: String = "",
        artist: String = "",
        durationSec: Long = 0L,
    ): ResolvedPlay {
        // 配置层已区分内置与自定义；空地址只作防御回落到内置服务
        val base = settings.baseUrl().ifBlank { SensitiveStrings.publicGatewayBase }
        // 默认北京自有解析串行第一、金标网关兜底（夜雨 2026-12-23 拍板：金标在他网络慢/不通
        // 会堵住北京）；亲手自定义只走自定义，用户排的通道顺序不受影响
        val chains = listOf<List<suspend () -> ResolvedPlay>>(
            listOf(
                { resolveByLxSource(base, platform, songId, quality, title, artist, durationSec) },
            ),
            listOf(
                { resolveByYieyu(base, platform, songId, quality, title, artist, durationSec) },
                {
                    resolveByLxSource(
                        SensitiveStrings.gatewayDefault, platform, songId, quality,
                        title, artist, durationSec, golden = true,
                    )
                },
            ),
        )[settings.usesBuiltInGateway().compareTo(false)]
        var lastError: Exception? = null
        for (chain in chains) {
            try {
                return chain()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: SourceError(502, "解析失败")
    }

    /** 降档梯子（外部 LX）：串行逐档试，完整明文首链即停，加密与试听只作兜底。 */
    private suspend fun resolveLadder(
        platform: MusicPlatform,
        quality: AudioQuality,
        tiers: List<AudioQuality> = SourceProtocol.ladder(quality, null),
        request: suspend (AudioQuality) -> ResolvedPlay,
    ): ResolvedPlay {
        // 瞬时 IO 同档延迟重试一次再判定；确定性答复不重试
        suspend fun attempt(tier: AudioQuality): ResolvedPlay = try {
            request(tier)
        } catch (e: Exception) {
            when {
                (e as? SourceError)?.isRateLimited == true -> throw e
                SourceProtocol.isTransientGatewayError(e) -> {
                    delay(TRANSIENT_RETRY_DELAY_MS)
                    request(tier)
                }
                else -> throw e
            }
        }
        var lastError: SourceError? = null
        var deferredFallback: ResolvedPlay? = null
        for (tier in tiers) {
            val resolved = try {
                attempt(tier)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SourceError) {
                if (e.isUnauthorized) {
                    throw SourceError(
                        e.code,
                        SourceProtocol.gatewayForbiddenMessage(platform, e.message),
                        e.cause,
                    )
                }
                if (e.code == 400) throw e
                if (SourceProtocol.isTransientGatewayError(e)) throw e
                if (e.isRateLimited) throw e
                lastError = e
                continue
            }
            val completePlain = !resolved.encrypted && !resolved.trial
            completePlain.takeIf { it }?.let { return resolved }
            deferredFallback = deferredFallback ?: resolved
        }
        deferredFallback?.let { return it }
        throw lastError ?: SourceError(502, "解析失败")
    }

    /** 内置自有协议：一请求带歌名歌手曲长，服务端内部梯子降档+跨源补链，拿到链立刻播不再请求。 */
    private suspend fun resolveByYieyu(
        base: String,
        platform: MusicPlatform,
        songId: String,
        quality: AudioQuality,
        title: String,
        artist: String,
        durationSec: Long,
    ): ResolvedPlay {
        val name = SourceProtocol.yieyuPlatformOf(platform)
            ?: throw SourceError(
                400,
                "夜雨解析不支持${platform.label}，请走个人登录直连或自定义音源脚本",
            )
        val id = platform.normalizeMusicId(songId).idOrThrow(platform)
        val key = gatewayKey().takeIf { it.isNotBlank() }
            ?: throw SourceError(401, "夜雨解析还没填 API KEY/卡密，去「夜雨解析」设置里填或恢复默认")
        val payload = buildJsonObject {
            put("platform", name)
            put("track_id", id)
            put("quality", quality.yieyuQualityWord)
            title.trim().takeIf { it.isNotEmpty() }?.let { put("title", it) }
            artist.trim().takeIf { it.isNotEmpty() }?.let { put("artist", it) }
            durationSec.takeIf { it > 0L }?.let { put("duration_seconds", it) }
        }.toString()
        val request = try {
            Request.Builder()
                .url(SourceProtocol.normalizeBase(base) + SensitiveStrings.yieyuResolvePath)
                .header("User-Agent", USER_AGENT)
                .header("Accept", HttpDefaults.MIME_APPLICATION_JSON)
                .header(SensitiveStrings.yieyuKeyHeader, key)
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
        } catch (e: IllegalArgumentException) {
            throw SourceError(400, "夜雨解析 API URL 不合法")
        }
        val body = execute(request)
        val stream = body["stream"] as? JsonObject
            ?: throw SourceError(
                502,
                ((body["error"] as? JsonObject)?.str("message")) ?: "夜雨解析没返回可用直链",
            )
        val url = SourceProtocol.absoluteGatewayUrl(base, stream.str("url"))
        return url?.takeIf {
            SourceProtocol.isValidHttpUrl(it) && !SourceProtocol.isErrorPlaceholder(it)
        }?.let { raw ->
            val https = SourceProtocol.toHttps(raw)
            ResolvedPlay(
                url = https,
                quality = SourceProtocol.qualityOf(stream.str("quality"), quality),
                expiresAtMs = SourceProtocol.expiresAtFromExpi(
                    stream.long("expires_in_seconds"),
                    System.currentTimeMillis(),
                ),
                encrypted = false,
                trial = stream.bool("trial") == true,
                fallbackUrl = raw.takeIf { it != https },
                headers = (stream["headers"] as? JsonObject)?.entries
                    ?.mapNotNull { (k, v) ->
                        (v as? JsonPrimitive)?.contentOrNull?.let { k to it }
                    }?.toMap().orEmpty(),
            )
        } ?: throw SourceError(502, "夜雨解析没返回可用直链（错误占位音频或形态不合法）")
    }

    private suspend fun resolveByLxSource(
        base: String,
        platform: MusicPlatform,
        songId: String,
        quality: AudioQuality,
        title: String,
        artist: String,
        durationSec: Long,
        golden: Boolean = false,
    ): ResolvedPlay {
        val code = listOf(
            SourceProtocol.lxPlatformOf(platform),
            SourceProtocol.ownPlatformOf(platform),
        )[(settings.usesBuiltInGateway() && !golden).compareTo(false)]
            ?: throw SourceError(
                400,
                "夜雨解析不支持${platform.label}，请走个人登录直连或自定义音源脚本",
            )
        val id = platform.normalizeMusicId(songId).idOrThrow(platform)
        gatewayKey().takeIf { it.isNotBlank() || golden }
            ?: throw SourceError(401, "自定义夜雨解析还没填 API KEY/卡密，去「夜雨解析」设置里填你的卡密或恢复默认")
        return resolveLadder(platform, quality) { tier ->
            val word = tier.qualityWord
            val body = getJson(
                SourceProtocol.lxMetadataUrl(
                    SourceProtocol.lxUrl(base, SensitiveStrings.lxUrlPath + "$code/${encode(id)}/$word"),
                    title,
                    artist,
                    durationSec,
                ),
            )
            val code2 = body.int("code")
            if (!SourceProtocol.isSuccess(code2)) {
                throw SourceError(code2?.let { normalizeCode(it) } ?: 502, body.str("msg") ?: "网关返回 code=$code2")
            }
            val data = body["data"]
            val rawUrl = when (data) {
                is JsonPrimitive -> data.contentOrNull
                is JsonObject -> (data["url"] as? JsonPrimitive)?.contentOrNull
                else -> null
            }
            // 网关代理音频时 data 是相对路径：按网关地址解析成绝对直链再判
            val url = SourceProtocol.absoluteGatewayUrl(base, rawUrl)
            if (SourceProtocol.isErrorPlaceholder(url) || !SourceProtocol.isValidHttpUrl(url)) {
                throw SourceError(502, "网关没返回可用直链（错误占位音频或形态不合法）")
            }
            val ext = body["ext"] as? JsonObject
            val qual = (ext?.get("qual") as? JsonPrimitive)?.contentOrNull
            val expi = (ext?.get("expi") as? JsonPrimitive)?.longOrNull
            val https = SourceProtocol.toHttps(url!!)
            ResolvedPlay(
                url = https,
                quality = SourceProtocol.qualityOf(qual ?: word, tier),
                expiresAtMs = SourceProtocol.expiresAtFromExpi(expi, System.currentTimeMillis()),
                // 金标原样：LX 不认 ekey；temp 不是完整链，只进梯子兜底
                encrypted = false,
                trial = SourceProtocol.isTrialQuality(qual),
                fallbackUrl = url.takeIf { it != https },
            )
        }
    }

    // ---------------------------------------------------------------- HTTP

    /** LX-Source 的 GET：密钥卡密优先、API_KEY 兜底，头/query 二选一。 */
    private suspend fun getJson(url: String): JsonObject {
        val key = gatewayKey()
        val request = try {
            Request.Builder()
                .url(SourceProtocol.lxKeyUrl(url, key, settings.keyInQuery()))
                .header("User-Agent", USER_AGENT)
                .header("Accept", HttpDefaults.MIME_APPLICATION_JSON)
                .apply {
                    SourceProtocol.lxKeyHeader(key, settings.keyHeader(), settings.keyInQuery())
                        ?.let { (name, value) -> header(name, value) }
                }
                .get()
                .build()
        } catch (e: IllegalArgumentException) {
            throw SourceError(400, "夜雨解析 API URL 不合法")
        }
        return execute(request)
    }

    private suspend fun execute(request: Request): JsonObject {
        var httpCode = 0
        val text = try {
            withContext(Dispatchers.IO) {
                client.executeCancellable(request) { response ->
                    httpCode = response.code
                    val source = response.body?.source()
                    val buffer = okio.Buffer()
                    var total = 0L
                    if (source != null) {
                        while (true) {
                            val read = source.read(buffer, READ_CHUNK)
                            if (read == -1L) break
                            total += read
                            if (total > MAX_RESPONSE_BYTES) {
                                throw SourceError(502, "夜雨解析响应过大（超过 ${MAX_RESPONSE_BYTES / 1024}KB）")
                            }
                        }
                    }
                    val body = buffer.readUtf8()
                    if (body.isBlank()) {
                        throw SourceError(response.code, "夜雨解析 HTTP ${response.code}（响应为空）")
                    }
                    body
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (!currentCoroutineContext().isActive) throw CancellationException(e.message)
            throw SourceError(503, "连不上夜雨解析：${e.message ?: "网络错误"}", e)
        }
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: throw SourceError(
                listOfNotNull(
                    SourceProtocol.CODE_RATE_LIMITED
                        .takeIf { httpCode == SourceProtocol.CODE_RATE_LIMITED },
                    502,
                ).first(),
                listOfNotNull(
                    "夜雨解析请求过于频繁，请稍后再试"
                        .takeIf { httpCode == SourceProtocol.CODE_RATE_LIMITED },
                    "夜雨解析返回的不是 JSON（API URL 填错或被反代改写）",
                ).first(),
            )
        val msg = root.str("message") ?: root.str("msg")
        val code = root.int("code")
        val failedCode = code != null && !SourceProtocol.isSuccess(code)
        if (httpCode == SourceProtocol.CODE_RATE_LIMITED ||
            (failedCode && SourceProtocol.isRateLimited(code, msg))
        ) {
            throw SourceError(
                SourceProtocol.CODE_RATE_LIMITED,
                msg?.lineSequence()?.first()?.take(160) ?: "夜雨解析请求过于频繁，请稍后再试",
            )
        }
        val failed = code != null && !SourceProtocol.isSuccess(code)
        val authFailed = code == SourceProtocol.CODE_UNAUTHORIZED || code == 401 ||
            httpCode == SourceProtocol.CODE_UNAUTHORIZED || httpCode == 401 ||
            (failed && root.bool("valid") != true &&
                msg?.contains("密钥") == true)
        if (authFailed) {
            throw SourceError(SourceProtocol.CODE_UNAUTHORIZED, msg ?: "夜雨解析拒绝了请求（鉴权失败）")
        }
        if (httpCode >= 400 && !SourceProtocol.isSuccess(code)) {
            throw SourceError(
                normalizeCode(httpCode),
                msg?.lineSequence()?.first()?.take(160)
                    ?: "夜雨解析 HTTP $httpCode",
            )
        }
        return root
    }

    private fun gatewayKey(): String =
        SourceProtocol.gatewayKeyValue(settings.gatewayCardKey(), settings.apiKey())

    private fun normalizeCode(code: Int): Int =
        code.takeIf { it in 100..599 } ?: 502

    private fun String.idOrThrow(platform: MusicPlatform): String =
        takeIf { it.isNotEmpty() }
            ?: throw SourceError(400, "这首歌没有可用的 ${platform.label} id")

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private companion object {
        const val TRANSIENT_RETRY_DELAY_MS = 800L
        const val CALL_TIMEOUT_MS = 10_000L
        const val PROBE_BYTES = 1024L
        const val READ_CHUNK = 16L * 1024
        const val MAX_RESPONSE_BYTES = 256L * 1024
        val USER_AGENT: String = HttpDefaults.USER_AGENT
    }
}

internal fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

/** 原样字符串字段（ekey 用）：只认 JSON 字符串类型，内容一字不改 */
internal fun JsonObject.rawString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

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

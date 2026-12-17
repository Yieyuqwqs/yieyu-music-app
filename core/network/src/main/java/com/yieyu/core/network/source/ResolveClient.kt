package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.CredentialPurpose
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.repository.normalizeMusicId
import com.yieyu.core.domain.util.HttpDefaults
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.network.account.PlatformAccountStore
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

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
)

/** 夜雨解析「id → 直链」：填了自建 API 地址走 LX 协议，没填走内嵌原生（网易/酷我/酷狗）。 */
@Singleton
class ResolveClient internal constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val settings: RemoteApiSettings,
    accountStore: PlatformAccountStore?,
    private val directResolver: DirectPlayResolver?,
    // 与 @Inject 次构造区分 JVM 签名：可空与非空在 JVM 同签名，不加标记编译撞车
    @Suppress("UNUSED_PARAMETER") testMarker: Unit? = null,
) {
    @Inject
    constructor(
        client: OkHttpClient,
        json: Json,
        settings: RemoteApiSettings,
        accountStore: PlatformAccountStore,
        directResolver: DirectPlayResolver,
    ) : this(
        client, json, settings,
        accountStore as PlatformAccountStore?,
        directResolver as DirectPlayResolver?,
    )

    // 内嵌平台请求走 PlatformHttp：个人登录 cookie 按域名白名单注入
    private val platformHttp = PlatformHttp(
        client, json, accountStore,
        credentialPurpose = CredentialPurpose.RESOLVE,
    )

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
    ): ResolvedPlay {
        // 用户填了自建 API 地址才走外部 LX；没填走内嵌，不依赖外部服务
        val external = settings.baseUrl().takeIf {
            settings.isCustomized() && it.isNotBlank()
        }
        return external?.let { resolveByLxSource(it, platform, songId, quality) }
            ?: resolveEmbedded(platform, songId, quality)
    }

    private suspend fun resolveEmbedded(
        platform: MusicPlatform,
        songId: String,
        quality: AudioQuality,
    ): ResolvedPlay = when (platform) {
        MusicPlatform.NETEASE -> resolveEmbeddedNetease(songId, quality)
        MusicPlatform.KUWO -> resolveEmbeddedKuwo(songId, quality)
        MusicPlatform.KUGOU -> directResolver
            ?.resolveDirect(
                Song(id = songId, title = "", artist = "", source = platform),
                quality,
            )
            ?: throw SourceError(502, "夜雨解析内嵌酷狗暂不可用")
        MusicPlatform.FANQIE ->
            throw SourceError(400, "夜雨解析不支持番茄听书")
        else -> throw SourceError(
            400,
            "夜雨解析内嵌不支持${platform.label}，请走个人登录直连或自定义音源脚本",
        )
    }

    private suspend fun resolveEmbeddedNetease(
        songId: String,
        quality: AudioQuality,
    ): ResolvedPlay {
        val id = MusicPlatform.NETEASE.normalizeMusicId(songId)
            .idOrThrow(MusicPlatform.NETEASE)
        // br 只有三档：同 br 的梯子档位去重，不重复打同一请求
        val tiers = SourceProtocol.ladder(quality, null)
            .distinctBy { neteaseBr(it) }
        return resolveLadder(MusicPlatform.NETEASE, quality, tiers) { tier ->
            val root = platformHttp.getJsonObject(
                SensitiveStrings.neteaseEnhancePlayerUrl +
                    "?ids=${encode("[$id]")}&br=${neteaseBr(tier)}",
                MusicPlatform.NETEASE.label,
                headers = mapOf("Referer" to SensitiveStrings.neteaseOriginSlash),
            ) ?: throw SourceError(502, "网易云播放接口返回的不是 JSON")
            parseNeteaseEnhance(root, tier)
                ?: throw SourceError(404, "网易云这首取不到直链（版权/VIP 或地区限制）")
        }
    }

    private suspend fun resolveEmbeddedKuwo(
        songId: String,
        quality: AudioQuality,
    ): ResolvedPlay {
        val rid = MusicPlatform.KUWO.normalizeMusicId(songId)
            .removePrefix("MUSIC_").idOrThrow(MusicPlatform.KUWO)
        val tiers = SourceProtocol.ladder(quality, null)
            .distinctBy { kuwoFormat(it) }
        return resolveLadder(MusicPlatform.KUWO, quality, tiers) { tier ->
            val root = platformHttp.getJsonObject(
                SensitiveStrings.kuwoAntiUrl +
                    "?type=convert_url3&rid=${encode(rid)}" +
                    "&format=${kuwoFormat(tier)}&response=url",
                MusicPlatform.KUWO.label,
                headers = mapOf("Referer" to SensitiveStrings.kuwoOrigin),
            ) ?: throw SourceError(502, "酷我播放接口返回的不是 JSON")
            parseKuwoAnti(root, tier)
                ?: throw SourceError(404, "酷我这首取不到直链（版权/VIP）")
        }
    }

    /** 降档梯子（外部 LX/内嵌共用）：串行逐档试，明文优先、加密只作兜底、鉴权/参数错误立即抛。 */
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
        var encryptedFallback: ResolvedPlay? = null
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
            if (!resolved.encrypted) return resolved
            encryptedFallback = encryptedFallback ?: resolved
        }
        encryptedFallback?.let { return it }
        throw lastError ?: SourceError(502, "解析失败")
    }

    private suspend fun resolveByLxSource(
        base: String,
        platform: MusicPlatform,
        songId: String,
        quality: AudioQuality,
    ): ResolvedPlay {
        val code = SourceProtocol.lxPlatformOf(platform)
            ?: throw SourceError(
                400,
                "夜雨解析自建网关不支持${platform.label}，请走个人登录直连或自定义音源脚本",
            )
        val id = platform.normalizeMusicId(songId).idOrThrow(platform)
        return resolveLadder(platform, quality) { tier ->
            val word = tier.qualityWord
            val body = getJson(
                SourceProtocol.lxUrl(base, SensitiveStrings.lxUrlPath + "$code/${encode(id)}/$word"),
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
                // 金标原样：LX 不认 ekey，首档拿到链直接交播放器
                encrypted = false,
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
            throw SourceError(503, "连不上夜雨解析自建网关：${e.message ?: "网络错误"}", e)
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

// 内嵌响应解析（纯函数，单测喂真实响应形态样本）

/** 网易云档位 → enhance/player/url 的 br */
internal fun neteaseBr(tier: AudioQuality): Int = when (tier) {
    AudioQuality.STANDARD -> 128_000
    AudioQuality.HIGH -> 320_000
    else -> 999_000
}

/** 酷我档位 → anti.s 的 format */
internal fun kuwoFormat(tier: AudioQuality): String = when (tier) {
    AudioQuality.STANDARD, AudioQuality.HIGH -> "mp3"
    else -> "flac"
}

/** 网易云 enhance/player/url：data[0].url 为空 = 这档没链（版权/VIP），降档再试 */
internal fun parseNeteaseEnhance(root: JsonObject, tier: AudioQuality): ResolvedPlay? {
    val entry = ((root["data"] as? JsonArray)?.firstOrNull() as? JsonObject)
        ?: return null
    val url = entry.str("url")
        ?.takeIf { SourceProtocol.isValidHttpUrl(it) && !SourceProtocol.isErrorPlaceholder(it) }
        ?: return null
    val br = entry.long("br") ?: 0L
    val https = SourceProtocol.toHttps(url)
    return ResolvedPlay(
        url = https,
        quality = when {
            br >= 900_000 -> AudioQuality.FLAC
            br >= 256_000 -> AudioQuality.HIGH
            br > 0 -> AudioQuality.STANDARD
            else -> tier
        },
        expiresAtMs = SourceProtocol.expiresAtFromExpi(
            entry.long("expi"), System.currentTimeMillis(),
        ),
        encrypted = false,
        fallbackUrl = url.takeIf { it != https },
    )
}

/** 酷我 anti.s response=url：JSON 的 url 字段就是直链 */
internal fun parseKuwoAnti(root: JsonObject, tier: AudioQuality): ResolvedPlay? {
    val url = root.str("url")
        ?.takeIf { SourceProtocol.isValidHttpUrl(it) && !SourceProtocol.isErrorPlaceholder(it) }
        ?: return null
    val https = SourceProtocol.toHttps(url)
    return ResolvedPlay(
        url = https,
        quality = listOfNotNull(
            AudioQuality.FLAC.takeIf { url.contains(".flac", ignoreCase = true) },
            tier.takeIf { it.ordinal <= AudioQuality.HIGH.ordinal },
            AudioQuality.HIGH,
        ).first(),
        expiresAtMs = null,
        encrypted = false,
        fallbackUrl = url.takeIf { it != https },
    )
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

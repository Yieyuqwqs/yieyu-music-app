package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.EncryptionInfo
import com.yieyu.core.domain.model.EncryptionScheme
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.repository.normalizeMusicId
import com.yieyu.core.domain.util.HttpDefaults
import com.yieyu.core.network.config.RemoteConfigRepository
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
    /** 同流备用 CDN 直链（哔哩 dash backupUrl 首条），主链失败自动切；与明文回退 fallbackUrl 区分 */
    val backupUrl: String? = null,
    /** 直链需要的请求头（如哔哩 dash 音频流的 Referer，缺了 CDN 回 403） */
    val headers: Map<String, String> = emptyMap(),
    /**
     * 加密信息（scheme + ekey 值）：网关回报形态合法的 ekey 时保留
     * 透传（此前值在网关层被丢、只剩 [encrypted] 布尔）。只内存，
     * 不落盘不进日志；有它必有 encrypted=true。ekey 形态坏时为
     * null 但 encrypted 照常 true，不静默降明文。
     */
    val encryption: EncryptionInfo? = null,
) {
    init {
        require(encryption == null || encrypted) {
            "有 EncryptionInfo 时 encrypted 必须为 true"
        }
    }
}

/**
 * 「id → 直链」的客户端。**只做解析，不做搜索**。
 *
 * 自动识别两种后端（结果按 base+key 缓存，点歌时乐观复用不先探测）：
 * 1. IKUN 系：`POST {base}/app/getUrl {platform,musicId,quality,authst}`，
 *    其中 authst 是用户自填的网关卡密（设置 → 解析服务 → 网关卡密，
 *    加密存本机）；卡密为空时回退 API_KEY，兼容旧配置。卡密只进这份
 *    发往解析网关的请求体，绝不发往平台域名。
 * 2. LX-Source：`GET {base}/api/v0/url/{pt}/{id}/{quality}`（`X-Request-Key` 或 `?key=`）
 */
@Singleton
class ResolveClient internal constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val settings: RemoteApiSettings,
    // 远程覆盖只以函数注入：生产走 RemoteConfigRepository，
    // 单测可直接给值，不必造 Android Context
    private val remoteBaseUrlOverride: () -> String?,
    private val remoteApiKeyOverride: () -> String?,
) {
    @Inject
    constructor(
        client: OkHttpClient,
        json: Json,
        settings: RemoteApiSettings,
        remoteConfig: RemoteConfigRepository,
    ) : this(
        client,
        json,
        settings,
        remoteConfig::baseUrlOverride,
        remoteConfig::apiKeyOverride,
    )

    // 探测缓存：签名只存哈希（不把密钥明文留在内存里）。
    // 秒播：探测本身是一次完整网关往返（实测约 1.6–1.7 秒，IKUN 探测
    // 还会真去上游解析 id=0），绝不能挡在点歌前面。已知类型时无论
    // 缓存多旧都乐观直发正式请求；只有响应信封形态对不上（服务端
    // 换了类型）才重新探测并重试一次。TTL 只决定 detect() 内部是否
    // 复用，不再决定点歌要不要先探测。
    private val detectLock = Any()
    private var cachedKind: ResolveKind? = null
    private var cachedSigHash: Int = 0
    private var cachedAtMs: Long = 0L

    // 旧版口径：网关层没有闸门——无串行锁、无最小间隔、无限流
    // 冷却。一次一请求靠上层（UrlResolver 串行优先/砍连环重试）
    // 保证；本层再加锁只会让预取/换源排队堵住点歌，冷却更会把
    // 一次限流放大成一段时间内所有歌都取不到链。限流答复如实
    // 上抛、梯子立即停（见 resolveLadder），不在本层退避重试。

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
                client.newBuilder()
                    .callTimeout(CALL_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .build().newCall(request).execute().use { response ->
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

    // ---------------------------------------------------------------- 解析

    suspend fun resolve(
        platform: MusicPlatform,
        songId: String,
        quality: AudioQuality,
    ): ResolvedPlay {
        val base = baseUrlOrThrow()
        val sigHash = credentialSig(base)
        val optimistic = synchronized(detectLock) {
            cachedKind?.takeIf { cachedSigHash == sigHash }
        }
        // 无缓存也不先探测：探测本身就是一次网关请求（IKUN 探针还
        // 真去上游解析 id=0），冷启动点第一首歌平白多打一次。
        // 按地址形态乐观直发（公网=IKUN、本地/局域网=LX，与探测
        // 顺序同口径），响应形态对不上走下面 WrongResolveKind
        // 重新探测——旧版就是直发正式请求，没有探测这一步。
        val kind = optimistic ?: if (SourceProtocol.probeLxFirst(base)) {
            ResolveKind.LX_SOURCE
        } else {
            ResolveKind.IKUN
        }
        return try {
            resolveByKind(kind, platform, songId, quality).also {
                // 乐观直发成功即定型写缓存：此前只在重探后才写，
                // 地址形态猜错时每首歌都先打错协议再重探
                rememberKind(kind, sigHash)
            }
        } catch (e: WrongResolveKind) {
            // 服务端换了类型而缓存还是旧的：重新探测，类型真变了才
            // 用新类型重试一次；没变就把原始失败如实抛，不空转
            val fresh = detect(force = true)
            if (fresh == kind) throw e.causeError
            resolveByKind(fresh, platform, songId, quality)
        }
    }

    private suspend fun resolveByKind(
        kind: ResolveKind,
        platform: MusicPlatform,
        songId: String,
        quality: AudioQuality,
    ): ResolvedPlay = when (kind) {
        ResolveKind.IKUN -> resolveByIkun(platform, songId, quality)
        ResolveKind.LX_SOURCE -> resolveByLxSource(platform, songId, quality)
    }

    /** 响应信封是另一种后端的形态：缓存类型已失效，触发重探 */
    private class WrongResolveKind(val causeError: SourceError) : Exception(causeError.message)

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

        return resolveLadder(platform, quality) { tier ->
            requestIkun(platform, platformCode, musicId, tier.qualityWord, tier)
        }
    }

    /**
     * 降档梯子（IKUN/LX 共用）：恢复最初能播版本的串行口径——
     * 档位从高到低一档一档试，明文优先于加密、加密只作全程兜底、
     * 鉴权/参数错误立即抛。后来加的首批并行对冲会同时向网关打
     * 两档请求，网关间歇断连时两档一起断、整条通道判死；串行
     * 一次只打一档，与旧接口行为一致。保留同档瞬时断连重试一次
     * （与旧口径不冲突：重试的还是同一档同一请求）。
     */
    private suspend fun resolveLadder(
        platform: MusicPlatform,
        quality: AudioQuality,
        request: suspend (AudioQuality) -> ResolvedPlay,
    ): ResolvedPlay {
        // 梯子回旧版口径：从请求档一路降到 128k，不设远程
        // minQuality 地板——地板会让「只有低档链」的歌整首取不到链，
        // 远程配置不许堵播放（minQuality 配置保留但不再参与取链）。
        val ladder = SourceProtocol.ladder(quality, null)
        // 瞬时 IO（连接被重置/断开、DNS 抖动）说明不了这一档有没有链：
        // 同档延迟重试一次再判定；确定性答复（无链 500/403/400）不重试。
        suspend fun attempt(tier: AudioQuality): ResolvedPlay = try {
            request(tier)
        } catch (e: Exception) {
            when {
                // 限流如实上抛：不退避重试、不降档连环打（旧版无此
                // 逻辑）。注意限流文案可能带 503，必须先于瞬时判定，
                // 否则会被误当瞬时断连再打一次。
                (e as? SourceError)?.isRateLimited == true -> throw e
                // 瞬时断连同档只重试一次（保留旧口径）
                SourceProtocol.isTransientGatewayError(e) -> {
                    delay(TRANSIENT_RETRY_DELAY_MS)
                    request(tier)
                }
                else -> throw e
            }
        }
        var lastError: SourceError? = null
        // 先记下「能出链但是加密的」那一档：全程没明文才拿它兜底
        var encryptedFallback: ResolvedPlay? = null
        for (tier in ladder) {
            val resolved = try {
                attempt(tier)
            } catch (e: CancellationException) {
                throw e
            } catch (e: WrongResolveKind) {
                throw e
            } catch (e: SourceError) {
                // 鉴权/参数错误再降档也没用（与旧串行一致）。
                // 403 统一换成可操作文案：QQ/酷狗网关 403 多为卡密
                // 提示，引导填网关卡密，并给登录直连/自定义源/换源三条路。
                if (e.isUnauthorized) {
                    throw SourceError(
                        e.code,
                        SourceProtocol.gatewayForbiddenMessage(platform, e.message),
                        e.cause,
                    )
                }
                // 400 多为这一档 quality 词不被网关支持：降档继续试，
                // 不把整条梯子判死（平台不支持/id 空的 400 在进梯子前已抛）
                if (e.code == 400) {
                    lastError = e
                    continue
                }
                // 瞬时断连同档已重试一次仍断：网关/网络层面断了，
                // 降档只会逐档连环打，停梯子如实上抛
                if (SourceProtocol.isTransientGatewayError(e)) throw e
                // 限流立即停梯子如实上抛，不降档连环打；交上层
                // 走直连/自定义源（不打网关）或如实报错。
                if (e.isRateLimited) throw e
                lastError = e
                continue
            }
            // 明文立即返回；汽水加密链也立即返回——它实测恒为 CENC
            // 加密、组装层必然拒绝（见 MusicApiServiceImpl），降档
            // 逐档再打也还是加密，白打满整条梯子才报错。其余平台
            // 加密档先记下、继续降档找明文，全程无明文才兜底。
            if (!resolved.encrypted || platform == MusicPlatform.QISHUI) {
                return resolved
            }
            if (encryptedFallback == null) encryptedFallback = resolved
        }
        // 全程只有加密档：交出去让播放器先试播，真不行再报「需要解密」
        encryptedFallback?.let { return it }
        throw lastError ?: SourceError(502, "解析失败")
    }

    private suspend fun requestIkun(
        platform: MusicPlatform,
        platformCode: String,
        musicId: String,
        qualityWord: String,
        requested: AudioQuality,
    ): ResolvedPlay {
        val payload = buildJsonObject {
            put("platform", platformCode)
            put("musicId", musicId)
            put("quality", qualityWord)
            // 协议字段：IKUN 系靠它认网关卡密。值取用户自填卡密，空时
            // 回退 API_KEY（见 authst()）；两者都没配就是空串——实测默认服务空串/缺失都放行。
            // 只进这份发往解析网关的请求体，不进 query/请求头、不发平台域名。
            put("authst", authst())
        }
        val base = baseUrlOrThrow()
        val body = postJson(SourceProtocol.ikunUrl(base), payload.toString())
        if (SourceProtocol.looksLikeLxEnvelope(body)) {
            // 缓存类型过期、服务端已换成 LX：立刻重探，别串行试完整条梯子
            throw WrongResolveKind(SourceError(502, "解析服务形态已变化，重新识别中"))
        }
        val code = body.int("code")
        if (!SourceProtocol.isSuccess(code)) {
            val message = body.str("message") ?: body.str("msg") ?: "解析服务返回 code=$code"
            val short = message.lineSequence().first().take(160)
            throw SourceError(if (code == null) 502 else normalizeCode(code), short)
        }
        // 自建网关可能回相对代理路径：先按网关地址解析成绝对直链再判，
        // 否则 200 的成功响应会被绝对地址判据逐档误杀（见 absoluteGatewayUrl）
        val url = SourceProtocol.absoluteGatewayUrl(base, body.str("url"))
        if (SourceProtocol.isErrorPlaceholder(url) || !SourceProtocol.isValidHttpUrl(url)) {
            throw SourceError(502, "解析服务没返回可用直链（占位音频或形态不合法，这首/这档没有可用直链）")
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
            // ekey 值保留透传（统一校验：形态坏返回 null，但上面
            // encrypted 照常 true 走加密兜底，不静默降明文）。
            // QQ 的 ekey 按 qmc2 归类是协议推断，真实样本未实证；
            // 其余平台方案未明，如实 UNSPECIFIED 不冒充。
            encryption = EncryptionInfo.create(
                if (platform == MusicPlatform.QQ) {
                    EncryptionScheme.QMC2
                } else {
                    EncryptionScheme.UNSPECIFIED
                },
                ekey,
            ),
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
        return resolveLadder(platform, quality) { tier ->
            val word = tier.qualityWord
            val body = getJson(SourceProtocol.lxUrl(base, "/url/$code/${encode(id)}/$word"))
            if (SourceProtocol.looksLikeIkunEnvelope(body)) {
                throw WrongResolveKind(SourceError(502, "解析服务形态已变化，重新识别中"))
            }
            val code2 = body.int("code")
            if (!SourceProtocol.isSuccess(code2)) {
                throw SourceError(if (code2 == null) 502 else normalizeCode(code2), body.str("msg") ?: "网关返回 code=$code2")
            }
            val data = body["data"]
            val rawUrl = when (data) {
                is JsonPrimitive -> data.contentOrNull
                is JsonObject -> (data["url"] as? JsonPrimitive)?.contentOrNull
                else -> null
            }
            // 网关代理音频时 data 是相对路径（/api/v1/file/...）：
            // 按网关地址解析成绝对直链再判占位/形态，200 不再被误杀
            val url = SourceProtocol.absoluteGatewayUrl(base, rawUrl)
            if (SourceProtocol.isErrorPlaceholder(url) || !SourceProtocol.isValidHttpUrl(url)) {
                throw SourceError(502, "网关没返回可用直链（占位音频或形态不合法）")
            }
            val ext = body["ext"] as? JsonObject
            val qual = (ext?.get("qual") as? JsonPrimitive)?.contentOrNull
            val expi = (ext?.get("expi") as? JsonPrimitive)?.longOrNull
            val https = SourceProtocol.toHttps(url!!)
            ResolvedPlay(
                url = https,
                // 没回报实际音质时以这一档为准（同 IKUN 的理由）
                quality = SourceProtocol.qualityOf(qual ?: word, tier),
                expiresAtMs = SourceProtocol.expiresAtFromExpi(expi, System.currentTimeMillis()),
                encrypted = false,
                fallbackUrl = url.takeIf { it != https },
            )
        }
    }

    // ---------------------------------------------------------------- 识别

    private suspend fun detect(force: Boolean = false): ResolveKind {
        val base = baseUrlOrThrow()
        val sigHash = credentialSig(base)
        if (!force) {
            synchronized(detectLock) {
                val kind = cachedKind
                if (kind != null && cachedSigHash == sigHash &&
                    System.currentTimeMillis() - cachedAtMs < DETECT_TTL_MS
                ) {
                    return kind
                }
            }
        }

        // 探测只跑一轮（旧版无探测、直发正式请求；现在也只在
        // 响应形态对不上时才走到这里）：一轮内串行探针、命中即
        // 定型。瞬时 IO 不再重试一轮——如实报 503 且不写缓存
        // （旧缓存也不清，下次点歌还能乐观复用），绝不把瞬时
        // 失败判成某种 kind 缓存下来。
        val round = probeOnce(base)
        if (round.kind != null) {
            rememberKind(round.kind, sigHash)
            return round.kind
        }
        // 探针被鉴权拒绝是确定性答复：网关在、密钥不对。以前这里
        // 一律报「既不是 IKUN 也不是 LX」，用户填对了本地网关地址
        // 只是 KEY 不对，却被告知地址类型不对，越查越偏。
        round.authError?.let { throw it }
        if (round.transientFailure) {
            throw SourceError(503, "连不上解析服务（连接被重置或网络瞬时故障），稍后再试")
        }
        // 两边都是确定性答复且都不像：地址填错，不空转重试
        throw SourceError(400, "这个地址既不是 IKUN 解析服务，也不是 LX-Source 网关")
    }

    /** 单个探针的结果：拿到信封，或失败且标明是否瞬时 IO / 是否鉴权拒绝 */
    private class ProbeResult(
        val body: JsonObject?,
        val transientFailure: Boolean,
        val authError: SourceError? = null,
    )

    /** 一轮探测的结论：定型的 kind（未定型为 null）+ 瞬时失败 / 鉴权拒绝标记 */
    private class ProbeRound(
        val kind: ResolveKind?,
        val transientFailure: Boolean,
        val authError: SourceError? = null,
    )

    /**
     * 一轮探测：串行探针，命中信封就定型、根本不打第二个探针
     * （双探针并行会同时向同一台网关打两个请求，探针打到对方未知
     * 路径上还可能挂住，徒增断连面）。
     *
     * 顺序按地址分（见 [SourceProtocol.probeLxFirst]）：本机/局域网
     * 地址先探 LX 源清单 GET /api/v0/（带密钥头或 ?key=，与正式
     * 取链同一形态）——本地 Go 网关是 LX-Source 类，先打 IKUN 的
     * POST /app/getUrl 到它身上轻则 404 白等、重则挂住；公网地址
     * 先探 IKUN（默认云端服务），没命中再探 LX，维持原口径。
     *
     * 异常不吞成无信息 null：瞬时 IO 必须让 [detect] 知道才能如实
     * 报连不上（只探一轮、不重试）；鉴权拒绝（403）也要带出来
     * 如实报密钥问题，而不是误判
     * 成「地址类型不对」。
     */
    private suspend fun probeOnce(base: String): ProbeRound {
        suspend fun probe(request: suspend () -> JsonObject): ProbeResult = try {
            ProbeResult(request(), transientFailure = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 限流不探第二个探针：如实上抛，不进冷却、不重试
            if ((e as? SourceError)?.isRateLimited == true) throw e
            ProbeResult(
                body = null,
                transientFailure = SourceProtocol.isTransientGatewayError(e),
                authError = (e as? SourceError)?.takeIf { it.isUnauthorized },
            )
        }
        suspend fun probeIkun(): ProbeResult = probe {
            postJson(
                SourceProtocol.ikunUrl(base),
                buildJsonObject {
                    put("platform", "wyy")
                    put("musicId", "0")
                    put("quality", "128k")
                    // 与正式请求同一形态（卡密优先、空回退 API_KEY），
                    // 避免探测被鉴权挡下误判服务类型
                    put("authst", authst())
                }.toString(),
            )
        }
        // LX 源清单探测：GET {base}/api/v0/，密钥头/query 与正式取链共用 getJson
        suspend fun probeLx(): ProbeResult = probe { getJson(SourceProtocol.lxUrl(base, "/")) }

        val first: ProbeResult
        val second: ProbeResult
        if (SourceProtocol.probeLxFirst(base)) {
            first = probeLx()
            if (first.body != null && first.body["source"] is JsonObject) {
                return ProbeRound(ResolveKind.LX_SOURCE, transientFailure = false)
            }
            second = probeIkun()
            val kind = SourceProtocol.detectKind(second.body, first.body)
            return ProbeRound(
                kind = kind,
                transientFailure = first.transientFailure || second.transientFailure,
                // 本地地址的鉴权拒绝优先按 LX 密钥问题报（它就是 LX 网关）
                authError = if (kind == null) gatewayAuthError(first.authError ?: second.authError) else null,
            )
        }
        first = probeIkun()
        if (first.body != null && SourceProtocol.looksLikeIkunEnvelope(first.body)) {
            return ProbeRound(ResolveKind.IKUN, transientFailure = false)
        }
        second = probeLx()
        val kind = SourceProtocol.detectKind(first.body, second.body)
        return ProbeRound(
            kind = kind,
            transientFailure = first.transientFailure || second.transientFailure,
            authError = if (kind == null) gatewayAuthError(second.authError ?: first.authError) else null,
        )
    }

    /** 探测期鉴权拒绝的可操作文案：保留服务端原话，指出该核对哪几项 */
    private fun gatewayAuthError(error: SourceError?): SourceError? {
        error ?: return null
        val server = error.message.lineSequence().firstOrNull()?.trim()
            ?.take(80)?.takeIf { it.isNotEmpty() }
        return SourceError(
            SourceProtocol.CODE_UNAUTHORIZED,
            buildString {
                append("网关拒绝了密钥（403")
                if (server != null) append("，服务端提示：$server")
                append("）。地址是通的，核对 设置 → 解析服务 里的 API_KEY；")
                append("LX-Source 网关还要确认 KEY_HEADER 头名（一般 X-Request-Key）")
                append("与 KEY_IN_QUERY 形态和网关要求一致（两种只开一种）。")
            },
            error.cause,
        )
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
        // 优先级：用户自建网关 > 远程配置热更新 > 出厂默认。
        // 远程配置只替没改过地址的人换默认服务（改 remote/config.json
        // 就能换，不用发版），不能盖掉用户明确填的自建网关。
        val configured = SourceProtocol.effectiveBaseUrl(
            userBaseUrl = settings.baseUrl(),
            userCustomized = settings.isCustomized(),
            remoteOverride = remoteBaseUrlOverride(),
        )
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

    /**
     * LX-Source 的 GET（源清单探测与正式取链共用）：密钥按
     * KEY_HEADER / KEY_IN_QUERY 二选一发送（见 [SourceProtocol.lxKeyHeader]），
     * 探测和取链形态一致，不会出现一边带 key 一边不带。
     */
    private suspend fun getJson(url: String): JsonObject {
        val key = apiKey()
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
            throw SourceError(400, "解析服务地址不合法")
        }
        return execute(request, "GET")
    }

    // 无闸门直发（旧版口径）：不串行排队、不设最小间隔、无冷却。
    // 一次一请求由上层保证；method 只作日志/排障标识保留签名。
    @Suppress("UNUSED_PARAMETER")
    private suspend fun execute(request: Request, method: String): JsonObject {
        var httpCode = 0
        val text = try {
            withContext(Dispatchers.IO) {
                // 可取消执行：切歌取消时真关 socket。网关恢复旧口径
                // （2026-12-13 夜雨拍板）：不套单请求 callTimeout，
                // 用客户端 connect12/read20/write20 秒口径等它回完，
                // 慢响应不被总时长一刀切——最初能播的版本就是这样，
                // 后加的 10 秒封顶会把慢档掐死、整条梯子判失败。
                client.executeCancellable(request) { response ->
                    httpCode = response.code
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
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (!currentCoroutineContext().isActive) throw CancellationException(e.message)
            // 保留 cause：detect 靠它区分连接重置（重试）与证书错误（不重试）
            throw SourceError(503, "连不上解析服务：${e.message ?: "网络错误"}", e)
        }
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
        if (root == null) {
            // HTTP 429 的响应体未必是 JSON：先认状态码再报格式
            if (httpCode == SourceProtocol.CODE_RATE_LIMITED) {
                throw SourceError(httpCode, "解析网关请求过于频繁，请稍后再试")
            }
            // 非 JSON 多为认错后端（LX 网关对 IKUN 路径回 HTML 404）：
            // 触发重新探测换协议，而不是整条梯子打错协议打满
            throw WrongResolveKind(
                SourceError(502, "解析服务返回的不是 JSON（地址填错或被反代改写）"),
            )
        }
        val msg = root.str("message") ?: root.str("msg")
        val code = root.int("code")
        // 限流统一成 429：业务码/文案/HTTP 状态任一命中都算，
        // 梯子据此立即停手如实上抛，不降档连环打（见 resolveLadder）
        val failedCode = code != null && !SourceProtocol.isSuccess(code)
        if (httpCode == SourceProtocol.CODE_RATE_LIMITED ||
            (failedCode && SourceProtocol.isRateLimited(code, msg))
        ) {
            throw SourceError(
                SourceProtocol.CODE_RATE_LIMITED,
                msg?.lineSequence()?.first()?.take(160) ?: "解析网关请求过于频繁，请稍后再试",
            )
        }
        // 只在「确实失败」时才按鉴权错误处理，避免成功响应里带鉴权字样被误杀。
        val failed = code != null && !SourceProtocol.isSuccess(code)
        val authFailed = code == SourceProtocol.CODE_UNAUTHORIZED || code == 401 ||
            httpCode == SourceProtocol.CODE_UNAUTHORIZED || httpCode == 401 ||
            (failed && root.bool("valid") != true &&
                msg?.contains("密钥") == true)
        if (authFailed) {
            throw SourceError(SourceProtocol.CODE_UNAUTHORIZED, msg ?: "解析服务拒绝了请求（鉴权失败）")
        }
        // HTTP 层失败且业务码没说成功：按 HTTP 状态分类上抛。
        // 此前只认业务码，HTTP 403/400 无 code 时变 502 逐档打满梯子。
        if (httpCode >= 400 && !SourceProtocol.isSuccess(code)) {
            throw SourceError(
                normalizeCode(httpCode),
                msg?.lineSequence()?.first()?.take(160)
                    ?: "解析服务 HTTP $httpCode",
            )
        }
        return root
    }

    /** 密钥与地址同优先级：自建网关只用用户自己的密钥，不收远程下发的那把 */
    private fun apiKey(): String = SourceProtocol.effectiveApiKey(
        userApiKey = settings.apiKey(),
        userCustomized = settings.isCustomized(),
        remoteOverride = remoteApiKeyOverride(),
    ).trim()

    /**
     * IKUN `authst`：用户自填网关卡密优先，空时回退 [apiKey]。
     * 只被 IKUN 正式请求与探测的请求体使用（目标恒为用户配置的解析
     * 网关）；LX 的请求头/query 仍只用 API_KEY，卡密不进那里，
     * 更不发往任何平台域名。
     */
    private fun authst(): String =
        SourceProtocol.authstValue(settings.gatewayCardKey(), apiKey())

    /**
     * 探测缓存签名：地址/API_KEY/卡密/密钥发送形态任一变化都重新识别，
     * 只存哈希不存明文。KEY_HEADER/KEY_IN_QUERY 必须进签名——改了
     * 密钥形态却复用旧探测结论，会把「形态不对被拒」缓存成类型结论。
     */
    private fun credentialSig(base: String): Int =
        (base + "|" + apiKey() + "|" + authst() + "|" +
            settings.keyHeader() + "|" + settings.keyInQuery()).hashCode()

    private fun normalizeCode(code: Int): Int = if (code in 100..599) code else 502

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private companion object {
        const val DETECT_TTL_MS = 5 * 60 * 1000L
        /** 梯子同档瞬时断连重试前的间隔：给网关喘口气，不连打 */
        const val TRANSIENT_RETRY_DELAY_MS = 800L
        /** 直链连通性自检的单请求硬超时（只管设置页自检，不管取链梯子） */
        const val CALL_TIMEOUT_MS = 10_000L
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

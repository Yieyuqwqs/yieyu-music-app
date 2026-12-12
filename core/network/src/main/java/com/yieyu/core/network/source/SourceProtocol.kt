package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.util.CleartextPolicy
import kotlinx.serialization.json.JsonObject

/**
 * 音源的公共协议常量。
 *
 * 分工（这就是本项目的核心约定）：
 * - **搜索 / 联想 / 歌词 / 封面：客户端自己做**（各平台公开接口，见 PlatformSearchProvider）
 * - **id → 直链：交给解析服务**（IKUN 系 `POST /app/getUrl`，或自建 LX-Source 网关）
 *
 * 解析服务有两种后端，[ResolveClient] 会自动识别：
 *
 * ```
 * IKUN 系（c.wwwweb.top 这种）：
 *   POST {base}/app/getUrl
 *   body {platform: wyy|qq|kugou|kuwo, musicId, quality}
 *   →    {code:200, url, ekey, quality, _cacheTTL, message}
 *
 * LX-Source 网关（127.0.0.1:1101 这种）：
 *   GET  {base}/api/v0/url/{pt}/{id}/{quality}   + X-Request-Key 或 ?key=
 *   →    {code:0|200, data:"<url>", ext:{qual, expi(秒)}}
 * ```
 */
object SourceProtocol {

    const val LX_PREFIX = "/api/v0"
    const val IKUN_PATH = "/app/getUrl"

    /** 成功码：IKUN 用 200，LX-Source 混用 0 与 200；缺失一律不算成功 */
    fun isSuccess(code: Int?): Boolean = code == 0 || code == 200

    const val CODE_UNAUTHORIZED = 403

    const val CODE_RATE_LIMITED = 429

    /**
     * 网关限流判定（纯函数，单测守）：HTTP/业务码 429，或服务端
     * 明说请求频繁。真机实证文案「请求过于频繁，请稍后再试」——
     * 这种答复再降档、再换源、再重试只会把限流打得更狠，
     * 调用方必须退避并停手（见 ResolveClient 冷却闸门）。
     */
    fun isRateLimited(code: Int?, message: String?): Boolean {
        if (code == CODE_RATE_LIMITED) return true
        val text = message?.lowercase() ?: return false
        return RATE_LIMIT_MARKERS.any { it in text }
    }

    private val RATE_LIMIT_MARKERS = listOf(
        "过于频繁",
        "请求频繁",
        "请求过快",
        "稍后再试", "冷却中",
        "too many requests",
        "rate limit",
        "rate-limit",
    )

    // ------------------------------------------------------------ 配置优先级

    /**
     * 实际生效的网关地址：**用户自建网关优先于远程配置**。
     *
     * 远程配置是给没改过地址的人热更默认服务的（默认服务挂了不用发版）；
     * 用户在设置里明确填了自建网关，远程下发再把它盖掉，等于用户改的
     * 地址永远不生效、还查不出为什么。用户没自定义时才用远程覆盖，
     * 远程也没给就用设置里的默认。
     */
    fun effectiveBaseUrl(
        userBaseUrl: String,
        userCustomized: Boolean,
        remoteOverride: String?,
    ): String = if (userCustomized) {
        userBaseUrl
    } else {
        remoteOverride?.takeIf { it.isNotBlank() } ?: userBaseUrl
    }

    /**
     * 实际生效的网关密钥，与 [effectiveBaseUrl] 同一套优先级：
     * 远程下发的密钥是配远程/默认网关的，用户用自建网关时把远程密钥
     * 发过去既对不上、也把密钥送给了不相干的服务器。
     */
    fun effectiveApiKey(
        userApiKey: String,
        userCustomized: Boolean,
        remoteOverride: String?,
    ): String = if (userCustomized) {
        userApiKey
    } else {
        remoteOverride?.takeIf { it.isNotBlank() } ?: userApiKey
    }

    /**
     * IKUN 请求体 `authst` 的实际值：**用户自填的网关卡密优先**，
     * 卡密为空时回退 [effectiveApiKey] 的结果（兼容此前把卡密填进
     * API_KEY、或自建网关只认 API_KEY 的用户，两边都不用改配置）。
     *
     * 卡密只进解析网关的请求体，绝不发往平台域名（平台直连的 authst
     * 是平台自己的 musickey，与这里无关、互不串用）。
     */
    fun authstValue(gatewayCardKey: String, apiKey: String): String =
        gatewayCardKey.trim().ifBlank { apiKey.trim() }

    /**
     * 落盘的 BASE_URL 算不算「用户显式保存的自建网关」。
     *
     * 难点只有一个地址：旧版出厂默认就是本机网关 `http://127.0.0.1:1101`，
     * 老版本保存任何设置都会把预填的这个值一起落盘——那份落盘不代表用户
     * 真在用本机网关（手机上没这个服务），必须回落云端默认、远程可覆盖。
     * 但用户**真的**在用本机网关时填的也是这个地址，两者字面完全相同，
     * 只能靠保存动作本身区分：
     * - [explicitSaved]：新版本每次保存非默认地址都打的显式标记，有标记
     *   就是用户亲手保存的，含 127.0.0.1:1101 本身，不回落、远程不覆盖；
     * - [hasExplicitCompanionConfig]：旧版本已保存用户的补救信号——同批
     *   落盘的 API_KEY/KEY_HEADER/KEY_IN_QUERY 与出厂默认不同、或用户
     *   开过明文开关，说明他是冲着这个网关配的（典型：填了地址+KEY），
     *   同样按显式保存处理，不必让他升级后重填一遍；
     * - 两者都没有的旧落盘 127.0.0.1:1101 = 出厂预填，不算自定义。
     *
     * 其余非默认地址只可能来自用户输入（出厂默认只有云端与旧本机两个），
     * 一律算自定义；与当前默认相同不算（设置页预填默认点保存不能把
     * 默认地址钉死，远程热更默认服务还要能跟上）。
     */
    fun isCustomizedGateway(
        storedBase: String?,
        explicitSaved: Boolean,
        defaultBase: String,
        legacyFactoryBase: String,
        hasExplicitCompanionConfig: Boolean,
    ): Boolean {
        val stored = normalizeBase(storedBase.orEmpty())
        if (stored.isBlank()) return false
        if (stored == normalizeBase(defaultBase)) return false
        if (stored == normalizeBase(legacyFactoryBase)) {
            return explicitSaved || hasExplicitCompanionConfig
        }
        return true
    }

    // ------------------------------------------------------------ LX 密钥发送

    /**
     * LX-Source 网关密钥的发送形态：**请求头与 query 二选一，绝不同时发**。
     * 探测（GET /api/v0/）与正式取链（GET /api/v0/url/...）共用这一套，
     * 免得探测带了 key、正式请求没带（或反过来）这种查不出来的不一致。
     *
     * [keyInQuery] = true 时密钥进 `?key=`（见 [lxKeyUrl]），请求头不发；
     * 否则进请求头，头名取用户配置的 KEY_HEADER，空白回落
     * [RemoteApiSettings.DEFAULT_KEY_HEADER]（LX-Source 认的 X-Request-Key）。
     * 密钥为空返回 null（无密钥网关不发空头）。
     */
    fun lxKeyHeader(apiKey: String, keyHeader: String, keyInQuery: Boolean): Pair<String, String>? {
        val key = apiKey.trim()
        if (key.isEmpty() || keyInQuery) return null
        val name = keyHeader.trim().ifBlank { RemoteApiSettings.DEFAULT_KEY_HEADER }
        return name to key
    }

    /** [lxKeyHeader] 的 query 形态：keyInQuery 时把密钥拼进 `?key=`，否则原样返回 */
    fun lxKeyUrl(url: String, apiKey: String, keyInQuery: Boolean): String {
        val key = apiKey.trim()
        if (key.isEmpty() || !keyInQuery) return url
        val separator = if (url.contains('?')) "&" else "?"
        val encoded = java.net.URLEncoder.encode(key, "UTF-8").replace("+", "%20")
        return "$url${separator}key=$encoded"
    }

    /**
     * 网关类型探测顺序：**本机/局域网地址先探 LX，公网地址先探 IKUN**。
     *
     * 本机/局域网网关几乎都是自建 LX-Source（127.0.0.1:1101 这类 Go 网关）：
     * 先打 IKUN 的 POST /app/getUrl 到它身上，轻则 404 白等一轮，重则
     * 未知路径处理慢/挂住，把点歌拖住；先探 GET /api/v0/ 源清单，
     * 命中直接定型，根本不打 IKUN 探针。公网默认服务是 IKUN 系，
     * 维持原串行口径（先 IKUN、没命中再探 LX），行为不变。
     */
    fun probeLxFirst(base: String): Boolean {
        val host = runCatching { java.net.URI(normalizeBase(base)).host }.getOrNull()
        return host != null && CleartextPolicy.isLocalOrPrivateHost(host)
    }

    // ------------------------------------------------------------ 探测瞬时失败

    /**
     * 探测失败是不是「瞬时 IO」：连接被重置、连不上、DNS 抖动、读超时。
     *
     * 这类失败说明不了网关是哪种类型——把一次重置判成「既不是 IKUN
     * 也不是 LX」是误报，判成某种 kind 再缓存更是错上加错。调用方
     * 应重试一次，仍失败就如实报连不上且不写探测缓存。
     * 鉴权（403）/参数（400）/非 JSON（502）是确定性答复，不算瞬时；
     * 证书类 SSL 错误重试也不会好，同样不算。
     */
    fun isTransientGatewayError(error: Throwable?): Boolean = when (error) {
        // execute() 把 IOException 统一包成 503 并保留 cause；
        // 无 cause 的 503 是服务端/反代回的 HTTP 503，同样值得重试
        is SourceError -> error.code == 503 &&
            (error.cause == null || isTransientIo(error.cause))
        else -> isTransientIo(error)
    }

    private fun isTransientIo(error: Throwable?): Boolean = when (error) {
        // SocketException 覆盖 connection reset / connect 失败；
        // EOFException 是服务端中途关连接的常见形态
        is java.net.SocketException,
        is java.io.EOFException,
        is java.net.UnknownHostException,
        is java.net.SocketTimeoutException,
        -> true
        else -> false
    }

    // ------------------------------------------------------------ 网关 403 文案

    /**
     * 网关 403 的可操作文案。
     *
     * QQ/酷狗经默认解析网关取链实测回 403（服务端提示多为卡密相关）。
     * 卡密由用户自己填（应用不内置）：先引导去设置填/核对卡密，
     * 再给出三条不依赖卡密的路：登录直连 / 自定义源 / 换源。
     * 其他平台的 403 多半是自建网关密钥不对，保留服务端原话不误导。
     */
    fun gatewayForbiddenMessage(platform: MusicPlatform, serverMessage: String?): String {
        val server = serverMessage?.lineSequence()?.firstOrNull()?.trim()
            ?.take(80)?.takeIf { it.isNotEmpty() }
        if (!platform.resolveBlocked) {
            return server ?: "解析服务拒绝了请求（鉴权失败）"
        }
        return buildString {
            append("${platform.label}经解析网关取链被拒绝（403")
            if (server != null) append("，服务端提示：$server")
            append("）。有网关卡密的话，到 设置 → 解析服务 → 网关卡密 填写或核对后重试；")
            append("没有卡密也可以改走三条路：")
            append("① 设置 → 平台账号登录，登录${platform.label}后走登录直连；")
            append("② 在设置里导入自定义源（落雪脚本）取链；")
            append("③ 换源：搜同一首歌的其他平台版本播放。")
        }
    }

    /**
     * ekey 是否代表「这条直链真的加密了」。
     *
     * 服务端在没加密时也会把这个字段回出来，形态是空串或字符串 `"null"`（实测两者都出现），
     * 只判断 `!= null` 会把正常的网易云也当成加密曲。
     */
    fun hasEkey(ekey: String?): Boolean {
        val value = ekey?.trim().orEmpty()
        return value.isNotEmpty() && !value.equals("null", ignoreCase = true)
    }

    /**
     * 归一化解析服务地址：**用户不用填结尾斜杠**。
     *
     * ```
     * c.wwwweb.top              → https://c.wwwweb.top
     * http://127.0.0.1:1101/    → http://127.0.0.1:1101
     * http://h:1101/api/v0      → http://h:1101
     * ```
     */
    fun normalizeBase(raw: String): String {
        var base = raw.trim()
        if (base.isEmpty() || base.any { it.isWhitespace() || it.isISOControl() }) return ""
        // query/fragment 不是服务地址的一部分，留着会让路径拼到 ? 后面；userinfo 更是钓鱼式写法
        base = base.substringBefore('#').substringBefore('?')
        if (!base.startsWith("http://", true) && !base.startsWith("https://", true)) {
            // 没有协议：本机/内网（或带端口的内网地址）走 http，其余走 https。
            // 注意不能用 startsWith("192.168.") 判断内网——192.168.evil.com 是公网域名。
            val host = hostOfAuthority(base.substringBefore('/'))
            base = if (isPrivateHost(host)) "http://$base" else "https://$base"
        }
        val authority = base.substringAfter("://").substringBefore('/')
        if (authority.isBlank() || '@' in authority) return ""
        val host = hostOfAuthority(authority)
        val port = portOfAuthority(authority)
        if (host.isBlank() || (port.isNotEmpty() && ((port.toIntOrNull() ?: 0) !in 1..65535))) return ""
        base = base.trimEnd('/')
        base = base.replace(Regex("/api/v0/*$", RegexOption.IGNORE_CASE), "")
        return base.trimEnd('/')
    }

    /** authority 里拆 host：IPv6 字面量 [::1]:1101 的 host 是 ::1，不是 "[" */
    private fun hostOfAuthority(authority: String): String =
        if (authority.startsWith("[")) {
            authority.substringAfter('[').substringBefore(']')
        } else {
            authority.substringBefore(':')
        }

    /** authority 里拆 port（无端口返回空串）；IPv6 只认 ] 后面的 :port */
    private fun portOfAuthority(authority: String): String =
        if (authority.startsWith("[")) {
            authority.substringAfter(']', "").removePrefix(":")
        } else {
            authority.substringAfter(':', "")
        }

    /**
     * 本机/局域网主机（自建网关常见形态）；公网域名哪怕长得像 IP 前缀也不算。
     * 判定本体在 domain 的 [CleartextPolicy]（网关请求/直链播放/地址补协议
     * 三处共用同一口径，不许各写一份慢慢漂移）。
     */
    fun isPrivateHost(host: String): Boolean = CleartextPolicy.isLocalOrPrivateHost(host)

    /**
     * 网关交回的直链归一成绝对地址。
     *
     * LX-Source 网关自己代理音频时，`data` 给的是相对代理路径
     * （实测占位音频就是 `data=/api/v1/file/er/error.mp3` 这一形态，
     * 成功直链同理是 `/api/v1/file/...`）：HTTP 与业务码都是 200、
     * 缓存命中 0ms 就回，客户端却拿「必须是绝对 http(s)」的判据
     * 把每一档都拒掉、梯子逐档重复打网关，看起来像网关全对、
     * 软件不认。相对引用按 HTTP 语义以网关地址为基准解析；
     * 占位判定在解析后照常命中，不会被这一步洗白。
     * 非 http(s) 绝对地址、带 userinfo、空白/控制字符一律返回 null。
     */
    fun absoluteGatewayUrl(base: String, raw: String?): String? {
        val url = raw?.trim().orEmpty()
        if (url.isEmpty() || url.any { it.isWhitespace() || it.isISOControl() } ||
            '\\' in url
        ) {
            return null
        }
        if (isValidHttpUrl(url)) return url
        val baseUri = runCatching {
            java.net.URI(normalizeBase(base) + "/")
        }.getOrNull() ?: return null
        val resolved = runCatching { baseUri.resolve(url) }.getOrNull() ?: return null
        return resolved.toString().takeIf { isValidHttpUrl(it) }
    }

    /** 直链必须是带 host 的 http(s)；file:/content:/javascript: 之类一律拒绝 */
    fun isValidHttpUrl(url: String?): Boolean {
        if (url.isNullOrBlank() || url.any { it.isWhitespace() || it.isISOControl() }) return false
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase()
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank() && uri.userInfo == null
    }

    /**
     * TTL 秒数 → 过期时刻。服务端给多少信多少会被一个天文数字骗到缓存永不过期
     * （甚至乘 1000 溢出成负数），所以钳到 [MAX_TTL_MS]。
     */
    fun expiresAtFromTtlSeconds(ttlSeconds: Long?, nowMs: Long): Long? {
        if (ttlSeconds == null || ttlSeconds <= 0L) return null
        return nowMs + minOf(ttlSeconds, MAX_TTL_MS / 1000L) * 1000L
    }

    /**
     * LX 网关的 expi 语义不统一：可能是「还能活多少秒」，也可能是 epoch 秒/毫秒。
     * 按量级归一并钳制：已过期的当没有过期信息（让上层按默认 TTL 处理），
     * 远未来的钳到上限，避免一条坏数据让直链缓存永不过期。
     */
    fun expiresAtFromExpi(expi: Long?, nowMs: Long): Long? {
        if (expi == null || expi <= 0L) return null
        val candidate = when {
            expi >= EPOCH_MS_FLOOR -> expi // epoch 毫秒
            expi >= EPOCH_SEC_FLOOR -> expi * 1000L // epoch 秒
            else -> nowMs + minOf(expi, MAX_TTL_MS / 1000L) * 1000L // 剩余秒数
        }
        if (candidate <= nowMs) return null
        return minOf(candidate, nowMs + MAX_TTL_MS)
    }

    private const val MAX_TTL_MS = 7L * 24 * 60 * 60 * 1000
    private const val EPOCH_SEC_FLOOR = 1_000_000_000L
    private const val EPOCH_MS_FLOOR = 1_000_000_000_000L

    fun lxUrl(base: String, path: String): String = normalizeBase(base) + LX_PREFIX + path
    fun ikunUrl(base: String): String = normalizeBase(base) + IKUN_PATH

    /**
     * 占位音频判定。
     *
     * 解析服务出错时 `url` 里仍可能是「错误提示音」（`…/er/error.mp3`），
     * 只判断「有没有 http 链接」就会把它当歌交给播放器 —— 表现是「点了不出声 / 一秒就停」。
     */
    private val ERROR_PLACEHOLDER = Regex("""/er{1,2}or\.mp3""", RegexOption.IGNORE_CASE)

    fun isErrorPlaceholder(url: String?): Boolean =
        url.isNullOrBlank() || ERROR_PLACEHOLDER.containsMatchIn(url)

    /**
     * 音频直链统一走 https（公网 CDN 实测同样 206）。
     * **本机/局域网直链不升级**：本地网关自己代理/回源的
     * `http://127.0.0.1:1101/...` 根本没有 TLS，硬改 https 只会让
     * 播放器去跟一个明文端口做握手、必然失败，还得等回退逻辑救；
     * 本地 http 本就自动放行（见 [CleartextPolicy]），原样交出去即可。
     */
    fun toHttps(url: String): String {
        if (!url.startsWith("http://", ignoreCase = true)) return url
        val host = runCatching { java.net.URI(url).host }.getOrNull()
        if (host != null && CleartextPolicy.isLocalOrPrivateHost(host)) return url
        return "https://" + url.substring("http://".length)
    }

    // ------------------------------------------------------------ 音质词汇

    /** 解析服务回报的**实际**音质 → 客户端档位 */
    fun qualityOf(word: String?, fallback: AudioQuality): AudioQuality =
        when (word?.trim()?.lowercase()) {
            // 与档位 apiValue 同名的词直接引用 apiValue，不再各写一份
            "master", "zhenpin", AudioQuality.MASTER.apiValue -> AudioQuality.MASTER
            "flac24bit", AudioQuality.FLAC_24BIT.apiValue, "fl24", "hi_res", "lossless_24bit" ->
                AudioQuality.FLAC_24BIT
            "flac", AudioQuality.FLAC.apiValue, "sq" -> AudioQuality.FLAC
            "320k", "192k", "hq", AudioQuality.HIGH.apiValue -> AudioQuality.HIGH
            "128k", AudioQuality.STANDARD.apiValue -> AudioQuality.STANDARD
            else -> fallback
        }

    /** 远程配置的 minQuality 词 → 档位；不认识/空白 = 不限制 */
    fun minQualityOf(word: String?): AudioQuality? = when (word?.trim()?.lowercase()) {
        "128k", AudioQuality.STANDARD.apiValue -> AudioQuality.STANDARD
        "320k", AudioQuality.HIGH.apiValue -> AudioQuality.HIGH
        "flac", AudioQuality.FLAC.apiValue -> AudioQuality.FLAC
        "flac24bit", AudioQuality.FLAC_24BIT.apiValue -> AudioQuality.FLAC_24BIT
        "master", AudioQuality.MASTER.apiValue -> AudioQuality.MASTER
        else -> null
    }

    /**
     * 降档梯子（档位版）：从请求档位往下，但**不许降到 minQuality 以下**；
     * 请求本身低于下限时从下限开始。以前 minQuality 只在远程配置里校验、
     * 从没真正参与解析，等于这个开关是摆设。
     */
    fun ladder(requested: AudioQuality, minQuality: AudioQuality?): List<AudioQuality> {
        val floor = minQuality?.ordinal ?: 0
        val start = maxOf(requested.ordinal, floor)
        return (start downTo floor).map { AudioQuality.entries[it] }
    }

    /**
     * 秒播梯子首批：本平台上次真正出明文链的档位低于请求档时，把
     * 「请求档 + 上次成功档」并行发——请求档成功照样拿高音质（不牺牲
     * 音质选择），请求档这首没有时上次成功档多半已在路上，不再串行
     * 等一次注定失败的往返（网关单步实测约 1.2–1.7 秒）。
     * 没有历史/历史不低于请求档/历史不在本梯子内时只发请求档，
     * 行为与纯串行一致，不平白给网关加倍请求。
     */
    fun ladderFirstBatch(
        ladder: List<AudioQuality>,
        lastPlainOrdinal: Int?,
    ): List<AudioQuality> {
        val top = ladder.firstOrNull() ?: return emptyList()
        val remembered = lastPlainOrdinal
            ?.let { AudioQuality.entries.getOrNull(it) }
            ?.takeIf { it in ladder && it.ordinal < top.ordinal }
            ?: return listOf(top)
        return listOf(top, remembered)
    }

    // ------------------------------------------------------------ 信封形态

    /**
     * IKUN 信封特征：message/url/ekey 至少其一，且没有 LX 的 source 对象。
     * LX 网关对未知路径也回带 code 的 JSON，只看 code 会误判。
     */
    fun looksLikeIkunEnvelope(root: JsonObject): Boolean =
        root["source"] !is JsonObject &&
            (root["message"] != null || root["url"] != null || root["ekey"] != null)

    /**
     * LX-Source 信封特征：源清单的 source 对象，或解析响应的
     * data/ext/msg 组合且没有 IKUN 的 message/url/ekey。
     * 用途：缓存的服务类型过期后乐观直发，响应形态对不上就立刻
     * 重新探测，而不是把整条降档梯子串行试完才发现认错了后端。
     */
    fun looksLikeLxEnvelope(root: JsonObject): Boolean =
        root["source"] is JsonObject ||
            (!looksLikeIkunEnvelope(root) &&
                (root["data"] != null || root["ext"] != null || root["msg"] != null))

    /**
     * 一轮探测的定型判定：IKUN 信封命中优先（与串行探测时一致），
     * 其次 LX 源清单的 source 对象；两边都没命中返回 null——是地址
     * 填错还是探针撞上瞬时 IO，由调用方结合失败形态决定重试/报错，
     * 这里绝不凭一次失败猜类型。
     */
    fun detectKind(ikunBody: JsonObject?, lxBody: JsonObject?): ResolveKind? = when {
        ikunBody != null && looksLikeIkunEnvelope(ikunBody) -> ResolveKind.IKUN
        lxBody != null && lxBody["source"] is JsonObject -> ResolveKind.LX_SOURCE
        else -> null
    }

    // ------------------------------------------------------------ 平台映射

    /** 客户端平台 → IKUN 的 platform 字段 */
    fun ikunPlatformOf(platform: MusicPlatform): String? = when (platform) {
        MusicPlatform.NETEASE -> "wyy"
        MusicPlatform.QQ -> "qq"
        MusicPlatform.KUGOU -> "kugou"
        MusicPlatform.KUWO -> "kuwo"
        // 实测（2026-12-11）：platform=qishui + 歌单详情 track id 回 code 200 有 url
        MusicPlatform.QISHUI -> MusicPlatform.QISHUI.apiValue
        else -> null
    }

    /** 客户端平台 → LX-Source 的二字码（汽水二字码未实测，不编造） */
    fun lxPlatformOf(platform: MusicPlatform): String? = when (platform) {
        MusicPlatform.NETEASE -> "wy"
        MusicPlatform.QQ -> "tx"
        MusicPlatform.KUGOU -> "kg"
        MusicPlatform.KUWO -> "kw"
        else -> null
    }

    /** 客户端搜索是否接通（完整或降级都算） */
    fun supportsClientSearch(platform: MusicPlatform): Boolean = platform.searchable

    fun noSearchMessage(platform: MusicPlatform): String =
        "${platform.label}未接入：没有可用的匿名公开搜索接口（实测确认），" +
            "解析服务也没有这个平台的映射"
}


// ---------------------------------------------------------------------------
// 注意：这两个必须是**文件级**扩展属性。
// 写成 object 里的成员扩展（val AudioQuality.xxx 放在 object 内）只有那个 object
// 内部看得见，外部用会报 Unresolved reference —— 这个坑已经踩过两次了。
// ---------------------------------------------------------------------------

/** 客户端五档 → 解析服务的 quality 词（IKUN 与 LX-Source 用同一套词） */
val AudioQuality.qualityWord: String
    get() = when (this) {
        AudioQuality.STANDARD -> "128k"
        AudioQuality.HIGH -> "320k"
        AudioQuality.FLAC -> "flac"
        AudioQuality.FLAC_24BIT -> "flac24bit"
        AudioQuality.MASTER -> "master"
    }

/** 拿不到就降档（解析服务对缺档一般回非 200 / url 为空） */
val AudioQuality.downgradeLadder: List<String>
    get() = when (this) {
        AudioQuality.STANDARD -> listOf("128k")
        AudioQuality.HIGH -> listOf("320k", "128k")
        AudioQuality.FLAC -> listOf("flac", "320k", "128k")
        AudioQuality.FLAC_24BIT -> listOf("flac24bit", "flac", "320k", "128k")
        AudioQuality.MASTER -> listOf("master", "flac24bit", "flac", "320k", "128k")
    }

/**
 * 音源层异常：带上传给 UI 的 code/message。
 * [cause] 保留底层 IO 异常形态，供瞬时失败判定（见
 * [SourceProtocol.isTransientGatewayError]），不进 UI 文案。
 */
class SourceError(
    val code: Int,
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    val isUnauthorized: Boolean get() = code == CODE_UNAUTHORIZED
    val isNotFound: Boolean get() = code == 404
    val isRateLimited: Boolean get() = SourceProtocol.isRateLimited(code, message)

    private companion object {
        const val CODE_UNAUTHORIZED = 403
    }
}

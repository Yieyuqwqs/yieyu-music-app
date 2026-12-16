package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.util.CleartextPolicy
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.domain.util.TextScan
import kotlinx.serialization.json.JsonObject

/** 音源的公共协议常量。 */
object SourceProtocol {

    val LX_PREFIX: String get() = SensitiveStrings.lxGatewayPrefix
    val IKUN_PATH: String get() = SensitiveStrings.ikunGetUrlPath

    /** 成功码：IKUN 用 200，LX-Source 混用 0 与 200；缺失一律不算成功 */
    fun isSuccess(code: Int?): Boolean = code == 0 || code == 200

    const val CODE_UNAUTHORIZED = 403

    const val CODE_RATE_LIMITED = 429

    /** 网关限流判定（纯函数，单测守）：HTTP/业务码 429，或服务端明说请求频繁；请求过于频繁，请稍后再试。 */
    fun isRateLimited(code: Int?, message: String?): Boolean =
        code == CODE_RATE_LIMITED ||
            message?.lowercase()?.let { text ->
                RATE_LIMIT_MARKERS.any { it in text }
            } == true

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

    /** 实际生效的网关地址：用户自建网关优先于远程配置。远程配置是给没改过地址的人热更默认服务的（默认服务挂了不用发版）；
     * 用户在设置里明确填了自建网关，远程下发再把它盖掉，等于用户改的地址永远不生效、还查不出为什么。 */
    fun effectiveBaseUrl(
        userBaseUrl: String,
        userCustomized: Boolean,
        remoteOverride: String?,
    ): String = listOfNotNull(
        userBaseUrl.takeIf { userCustomized },
        remoteOverride?.takeIf { it.isNotBlank() },
        userBaseUrl,
    ).first()

    /** 实际生效的网关密钥，与 [effectiveBaseUrl] 同一套优先级：远程下发的密钥是配远程/默认网关的，
     * 用户用自建网关时把远程密钥发过去既对不上、也把密钥送给了不相干的服务器。 */
    fun effectiveApiKey(
        userApiKey: String,
        userCustomized: Boolean,
        remoteOverride: String?,
    ): String = listOfNotNull(
        userApiKey.takeIf { userCustomized },
        remoteOverride?.takeIf { it.isNotBlank() },
        userApiKey,
    ).first()

    /** IKUN 请求体 `authst` 的实际值：用户自填的网关卡密优先，
     * 卡密为空时回退 [effectiveApiKey] 的结果兼容此前把卡密填进 API_KEY、或自建网关只认 API_KEY 的用户。 */
    fun authstValue(gatewayCardKey: String, apiKey: String): String =
        gatewayCardKey.trim().ifBlank { apiKey.trim() }

    /** 落盘的 BASE_URL 算不算「用户显式保存的自建网关」。 */
    fun isCustomizedGateway(
        storedBase: String?,
        explicitSaved: Boolean,
        defaultBase: String,
        legacyFactoryBase: String,
        hasExplicitCompanionConfig: Boolean,
    ): Boolean {
        val stored = normalizeBase(storedBase.orEmpty())
        return stored.isNotBlank() &&
            stored != normalizeBase(defaultBase) &&
            (stored != normalizeBase(legacyFactoryBase) ||
                explicitSaved || hasExplicitCompanionConfig)
    }

    // ------------------------------------------------------------ LX 密钥发送

    /** LX-Source 网关密钥的发送形态：请求头与 query 二选一，绝不同时发。 */
    fun lxKeyHeader(apiKey: String, keyHeader: String, keyInQuery: Boolean): Pair<String, String>? =
        apiKey.trim().takeIf { it.isNotEmpty() && !keyInQuery }?.let { key ->
            keyHeader.trim().ifBlank { RemoteApiSettings.DEFAULT_KEY_HEADER } to key
        }

    /** [lxKeyHeader] 的 query 形态：keyInQuery 时把密钥拼进 `?key=`，否则原样返回 */
    fun lxKeyUrl(url: String, apiKey: String, keyInQuery: Boolean): String =
        apiKey.trim().takeIf { it.isNotEmpty() && keyInQuery }?.let { key ->
            val separator = "&".takeIf { url.contains('?') } ?: "?"
            val encoded = java.net.URLEncoder.encode(key, "UTF-8")
                .replace("+", "%20")
            "$url${separator}key=$encoded"
        } ?: url

    /** 网关类型探测顺序：本机/局域网地址先探 LX，公网地址先探 IKUN。 */
    fun probeLxFirst(base: String): Boolean {
        val host = runCatching { java.net.URI(normalizeBase(base)).host }.getOrNull()
        return host != null && CleartextPolicy.isLocalOrPrivateHost(host)
    }

    // ------------------------------------------------------------ 探测瞬时失败

    /** 探测失败是不是「瞬时 IO」：连接被重置、连不上、DNS 抖动、
     * 读超时。这类失败说明不了网关是哪种类型——把一次重置判成「既不是 IKUN 也不是 LX」是误报，判成某种 kind 再缓存更是错上加错。 */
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

    /** 网关 403 的可操作文案。QQ/酷狗经默认解析网关取链实测回 403（服务端提示多为卡密相关）。卡密由用户
     * 自己填（应用不内置）：先引导去设置填/核对卡密，再给出三条不依赖卡密的路：登录直连 / 自定义源 / 换源。 */
    fun gatewayForbiddenMessage(platform: MusicPlatform, serverMessage: String?): String {
        val server = serverMessage?.lineSequence()?.firstOrNull()?.trim()
            ?.take(80)?.takeIf { it.isNotEmpty() }
        return platform.takeIf { it.resolveBlocked }?.let {
            buildString {
                append("${platform.label}经解析网关取链被拒绝（403")
                server?.let { append("，服务端提示：$it") }
                append("）。有网关卡密的话，到 设置 → 解析服务 → 网关卡密 填写或核对后重试；")
                append("没有卡密也可以改走三条路：")
                append("① 设置 → 平台账号登录，登录${platform.label}后走登录直连；")
                append("② 在设置里导入自定义源（落雪脚本）取链；")
                append("③ 换源：搜同一首歌的其他平台版本播放。")
            }
        } ?: (server ?: "解析服务拒绝了请求（鉴权失败）")
    }

    /** ekey 是否代表「这条直链真的加密了」。服务端在没加密时也会把这个字段回出来，
     * 形态是空串或字符串 `"null"`（实测两者都出现），只判断 `!= null` 会把正常的网易云也当成加密曲。 */
    fun hasEkey(ekey: String?): Boolean {
        val value = ekey?.trim().orEmpty()
        return value.isNotEmpty() && !value.equals("null", ignoreCase = true)
    }

    /** 归一化解析服务地址：用户不用填结尾斜杠。 */
    fun normalizeBase(raw: String): String =
        raw.trim()
            .takeIf { it.isNotEmpty() && it.none { ch -> ch.isWhitespace() || ch.isISOControl() } }
            // query/fragment 不是服务地址的一部分，留着会让路径拼到 ? 后面；userinfo 更是钓鱼式写法
            ?.substringBefore('#')?.substringBefore('?')
            ?.let { base ->
                // 没有协议：本机/内网走 http，其余走 https（192.168.evil.com 是公网域名）
                listOfNotNull(
                    base.takeIf {
                        it.startsWith("http://", true) ||
                            it.startsWith("https://", true)
                    },
                    ("http://".takeIf {
                        isPrivateHost(hostOfAuthority(base.substringBefore('/')))
                    } ?: "https://") + base,
                ).first()
            }
            ?.takeIf { base ->
                val authority = base.substringAfter("://").substringBefore('/')
                val host = hostOfAuthority(authority)
                val port = portOfAuthority(authority)
                authority.isNotBlank() && '@' !in authority &&
                    host.isNotBlank() &&
                    (port.isEmpty() || (port.toIntOrNull() ?: 0) in 1..65535)
            }
            ?.trimEnd('/')
            // 结尾 /api/v0 后缀剥掉（上面已 trimEnd 斜杠，后缀后无斜杠残留）
            ?.let { base ->
                base.dropLast(7).takeIf {
                    base.length >= 7 &&
                        TextScan.startsWithIgnoreCase(base, base.length - 7, SensitiveStrings.lxGatewayPrefix)
                } ?: base
            }
            ?.trimEnd('/')
            .orEmpty()

    /** authority 里拆 host：IPv6 字面量 [::1]:1101 的 host 是 ::1，不是 "[" */
    private fun hostOfAuthority(authority: String): String =
        authority.takeIf { it.startsWith("[") }
            ?.substringAfter('[')?.substringBefore(']')
            ?: authority.substringBefore(':')

    /** authority 里拆 port（无端口返回空串）；IPv6 只认 ] 后面的 :port */
    private fun portOfAuthority(authority: String): String =
        authority.takeIf { it.startsWith("[") }
            ?.substringAfter(']', "")?.removePrefix(":")
            ?: authority.substringAfter(':', "")

    /** 本机/局域网主机（自建网关常见形态）；公网域名哪怕长得像 IP 前缀也不算。判定本体在 domain 的 [
     * CleartextPolicy]（网关请求/直链播放/地址补协议三处共用同一口径，不许各写一份慢慢漂移）。 */
    fun isPrivateHost(host: String): Boolean = CleartextPolicy.isLocalOrPrivateHost(host)

    /** 网关交回的直链归一成绝对地址。 */
    fun absoluteGatewayUrl(base: String, raw: String?): String? {
        val url = raw?.trim().orEmpty().takeIf {
            it.isNotEmpty() &&
                it.none { ch -> ch.isWhitespace() || ch.isISOControl() } &&
                '\\' !in it
        } ?: return null
        return listOf<() -> String?>(
            { url.takeIf { isValidHttpUrl(it) } },
            {
                runCatching { java.net.URI(normalizeBase(base) + "/") }
                    .getOrNull()
                    ?.let { baseUri ->
                        runCatching { baseUri.resolve(url) }.getOrNull()
                    }?.toString()?.takeIf { isValidHttpUrl(it) }
            },
        ).firstNotNullOfOrNull { it() }
    }

    /** 直链必须是带 host 的 http(s)；file:/content:/javascript: 之类一律拒绝 */
    fun isValidHttpUrl(url: String?): Boolean =
        url?.takeIf {
            it.isNotBlank() &&
                it.none { ch -> ch.isWhitespace() || ch.isISOControl() }
        }?.let { runCatching { java.net.URI(it) }.getOrNull() }
            ?.let { uri ->
                uri.scheme?.lowercase() in setOf("http", "https") &&
                    !uri.host.isNullOrBlank() && uri.userInfo == null
            } ?: false

    /** TTL 秒数 → 过期时刻。服务端给多少信多少会被一个天文数字骗到缓存永不过期（甚至乘 1000 溢出成负数），
     * 所以钳到 [MAX_TTL_MS]。 */
    fun expiresAtFromTtlSeconds(ttlSeconds: Long?, nowMs: Long): Long? =
        ttlSeconds?.takeIf { it > 0L }
            ?.let { nowMs + minOf(it, MAX_TTL_MS / 1000L) * 1000L }

    /** LX 网关的 expi 语义不统一：可能是「还能活多少秒」，也可能是 epoch 秒/毫秒。按量级归一并钳制：
     * 已过期的当没有过期信息（让上层按默认 TTL 处理），远未来的钳到上限，避免一条坏数据让直链缓存永不过期。 */
    fun expiresAtFromExpi(expi: Long?, nowMs: Long): Long? {
        val value = expi?.takeIf { it > 0L } ?: return null
        val candidate = when {
            value >= EPOCH_MS_FLOOR -> value // epoch 毫秒
            value >= EPOCH_SEC_FLOOR -> value * 1000L // epoch 秒
            else -> nowMs + minOf(value, MAX_TTL_MS / 1000L) * 1000L // 剩余秒数
        }
        return candidate.takeIf { it > nowMs }
            ?.let { minOf(it, nowMs + MAX_TTL_MS) }
    }

    private const val MAX_TTL_MS = 7L * 24 * 60 * 60 * 1000
    private const val EPOCH_SEC_FLOOR = 1_000_000_000L
    private const val EPOCH_MS_FLOOR = 1_000_000_000_000L

    fun lxUrl(base: String, path: String): String = normalizeBase(base) + LX_PREFIX + path
    fun ikunUrl(base: String): String = normalizeBase(base) + IKUN_PATH
    fun checkAuthUrl(base: String): String =
        normalizeBase(base) + SensitiveStrings.ikunCheckAuthPath

    /** 占位音频判定。解析服务出错时 `url` 里仍可能是「错误提示音」（`…/er/error.mp3`），
     * 只判断「有没有 http 链接」就会把它当歌交给播放器 —— 表现是「点了不出声 / 一秒就停」。 */
    fun isErrorPlaceholder(url: String?): Boolean =
        url.isNullOrBlank() || TextScan.containsErrorPlaceholderMp3(url)

    /** 音频直链统一走 https：口径本体在 domain 的 [CleartextPolicy.toHttps]，网关/直连/脚本三处共用。 */
    fun toHttps(url: String): String = CleartextPolicy.toHttps(url)

    // ------------------------------------------------------------ 音质词汇

    /** 解析服务回报的**实际**音质 → 客户端档位 */
    fun qualityOf(word: String?, fallback: AudioQuality): AudioQuality =
        when (word?.trim()?.lowercase()) {
            // 与档位 apiValue 同名的词直接引用 apiValue，不再各写一份
            // lx-source-next 的 dolby/atmos/sky 是 VIP/SVIP 空间音频档，归最高档
            "master", "zhenpin", "dolby", "atmos", "sky", AudioQuality.MASTER.apiValue ->
                AudioQuality.MASTER
            "flac24bit", AudioQuality.FLAC_24BIT.apiValue, "fl24", "hires", "hi_res", "lossless_24bit" ->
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

    /** 降档梯子（档位版）：从请求档位往下，但不许降到 minQuality 以下；
     * 请求本身低于下限时从下限开始。以前 minQuality 只在远程配置里校验、从没真正参与解析，等于这个开关是摆设。 */
    fun ladder(requested: AudioQuality, minQuality: AudioQuality?): List<AudioQuality> {
        val floor = minQuality?.ordinal ?: 0
        val start = maxOf(requested.ordinal, floor)
        val full = (start downTo floor).map { AudioQuality.entries[it] }
        // 无下限时封顶三档（请求档→320k→128k）：逐档全试是请求放大源头
        return when (floor) {
            0 -> listOfNotNull(
                full.firstOrNull(),
                full.firstOrNull { it.ordinal <= AudioQuality.HIGH.ordinal },
                full.lastOrNull(),
            ).distinct()
            else -> full
        }
    }

    /** 秒播梯子首批：本平台上次真正出明文链的档位低于请求档时，把「请求档 + 上次成功档」并行发——请求档成功照样
     * 拿高音质（不牺牲音质选择），请求档这首没有时上次成功档多半已在路上。 */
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

    /** IKUN 信封特征：message/url/ekey 至少其一，
     * 且没有 LX 的 source 对象。LX 网关对未知路径也回带 code 的 JSON，只看 code 会误判。 */
    fun looksLikeIkunEnvelope(root: JsonObject): Boolean =
        root["source"] !is JsonObject &&
            (root["message"] != null || root["url"] != null || root[SensitiveStrings.ekeyField] != null)

    /** LX-Source 信封特征：源清单的 source 对象，或解析响应的 data/ext 字段且没有
     * IKUN 的 message/url/ekey。 */
    fun looksLikeLxEnvelope(root: JsonObject): Boolean =
        root["source"] is JsonObject ||
            (!looksLikeIkunEnvelope(root) &&
                (root["data"] != null || root["ext"] != null))

    /** 一轮探测的定型判定：IKUN 信封命中优先（与串行探测时一致），其次 LX 源清单的 source 对象；
     * 两边都没命中返回 null——是地址填错还是探针撞上瞬时 IO，由调用方结合失败形态决定重试/报错。 */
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

    fun noSearchMessage(platform: MusicPlatform): String =
        "${platform.label}未接入：没有可用的匿名公开搜索接口（实测确认），" +
            "解析服务也没有这个平台的映射"
}


// 注意：这两个必须是文件级扩展属性。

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

/** 音源层异常：带上传给 UI 的 code/message。 */
class SourceError(
    val code: Int,
    override val message: String,
    cause: Throwable? = null,
    /** 占位/形态不合法这类降档也不会变的失败：梯子立即停，不逐档刷 */
    val definitive: Boolean = false,
) : Exception(message, cause) {
    val isUnauthorized: Boolean get() = code == CODE_UNAUTHORIZED
    val isRateLimited: Boolean get() = SourceProtocol.isRateLimited(code, message)

    private companion object {
        const val CODE_UNAUTHORIZED = 403
    }
}

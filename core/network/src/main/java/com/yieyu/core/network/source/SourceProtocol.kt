package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.util.CleartextPolicy
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.domain.util.TextScan

/** 音源的公共协议常量。 */
object SourceProtocol {

    val LX_PREFIX: String get() = SensitiveStrings.lxGatewayPrefix

    /** 成功码：LX-Source 混用 0 与 200；缺失一律不算成功 */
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

    /** 夜雨解析密钥：卡密优先，空时回退 API_KEY。 */
    fun gatewayKeyValue(gatewayCardKey: String, apiKey: String): String =
        gatewayCardKey.trim().ifBlank { apiKey.trim() }

    data class GatewaySelection(
        val baseUrl: String,
        val apiKey: String,
        val customized: Boolean,
        val builtIn: Boolean,
    )

    /** 新装与旧出厂预填走内置服务；显式地址或配套凭据原样保留。 */
    fun effectiveGateway(
        storedBase: String?,
        explicitSaved: Boolean,
        factoryBase: String,
        legacyBase: String,
        publicBase: String,
        legacyPublicBase: String,
        publicToken: String,
        storedApiKey: String?,
        hasCompanionConfig: Boolean,
        legacyPublicBases: Set<String> = emptySet(),
    ): GatewaySelection {
        val addressCustom = isCustomizedGateway(
            storedBase,
            explicitSaved,
            factoryBase,
            legacyBase,
            legacyPublicBase,
            hasCompanionConfig,
            legacyPublicBases,
        )
        return listOf(
            GatewaySelection(
                publicBase,
                publicToken,
                customized = false,
                builtIn = true,
            ) to (normalizeBase(storedBase.orEmpty()) == normalizeBase(publicBase)),
            GatewaySelection(
                normalizeBase(storedBase.orEmpty()),
                storedApiKey.orEmpty(),
                customized = true,
                builtIn = false,
            ) to addressCustom,
            GatewaySelection(
                legacyBase,
                storedApiKey.orEmpty(),
                customized = true,
                builtIn = false,
            ) to hasCompanionConfig,
            GatewaySelection(
                publicBase,
                publicToken,
                customized = false,
                builtIn = true,
            ) to true,
        ).first { it.second }.first
    }

    /** 落盘的 BASE_URL 算不算「用户显式保存的自建网关」。 */
    fun isCustomizedGateway(
        storedBase: String?,
        explicitSaved: Boolean,
        defaultBase: String,
        legacyFactoryBase: String,
        legacyPublicBase: String,
        hasExplicitCompanionConfig: Boolean,
        legacyPublicBases: Set<String> = emptySet(),
    ): Boolean {
        val stored = normalizeBase(storedBase.orEmpty())
        return stored.isNotBlank() &&
            stored != normalizeBase(defaultBase) &&
            when (stored) {
                // 域名版内置预填被备案拦截，迁回 IP；带配套凭据的是亲手自定义
                normalizeBase(legacyPublicBase) -> hasExplicitCompanionConfig
                in legacyPublicBases.map { normalizeBase(it) } -> hasExplicitCompanionConfig
                normalizeBase(legacyFactoryBase) ->
                    explicitSaved || hasExplicitCompanionConfig
                else -> true
            }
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
            val encoded = encodeQuery(key)
            "$url${separator}key=$encoded"
        } ?: url

    /** 跨源严格匹配元数据只随夜雨解析 LX 请求走；空字段不拼，避免服务端拿空值猜歌。 */
    fun lxMetadataUrl(
        url: String,
        title: String,
        artist: String,
        durationSec: Long,
    ): String = listOfNotNull(
        title.trim().takeIf { it.isNotEmpty() }?.let { "title=${encodeQuery(it)}" },
        artist.trim().takeIf { it.isNotEmpty() }?.let { "artist=${encodeQuery(it)}" },
        durationSec.takeIf { it > 0L }?.let { "duration=$it" },
    ).takeIf { it.isNotEmpty() }?.let { parts ->
        url + ("&".takeIf { url.contains('?') } ?: "?") + parts.joinToString("&")
    } ?: url

    private fun encodeQuery(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    // ------------------------------------------------------------ 瞬时失败

    /** 失败是不是「瞬时 IO」：连接被重置、连不上、DNS 抖动、读超时。 */
    fun isTransientGatewayError(error: Throwable?): Boolean = when (error) {
        // execute() 把 IOException 包成 503 并保留 cause；无 cause 的 HTTP 503 是该档不可用，梯子继续降档
        is SourceError -> error.code == 503 && isTransientIo(error.cause)
        else -> isTransientIo(error)
    }

    /** LX ext.qual=temp 是试听链，不是完整歌曲链。 */
    fun isTrialQuality(word: String?): Boolean =
        word?.trim()?.lowercase() == "temp"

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

    // ------------------------------------------------------------ 夜雨解析 403 文案

    /** 网关 403 的可操作文案：自定义配置可核对或恢复内置服务。 */
    fun gatewayForbiddenMessage(platform: MusicPlatform, serverMessage: String?): String {
        val server = serverMessage?.lineSequence()?.firstOrNull()?.trim()
            ?.take(80)?.takeIf { it.isNotEmpty() }
        return buildString {
            append("${platform.label}经夜雨解析取链被拒绝（403")
            server?.let { append("，服务端提示：$it") }
            append("）。到 设置 → 夜雨解析 核对自定义网关的 API URL、夜雨解析卡密与 API_KEY，或恢复默认内置服务；")
            append("也可以改走个人登录直连或自定义音源脚本。")
        }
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

    /** 占位音频判定。夜雨解析出错时 `url` 里仍可能是「错误提示音」（`…/er/error.mp3`），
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
            "master", "studio", "zhenpin", "dolby", "atmos", "sky", AudioQuality.MASTER.apiValue ->
                AudioQuality.MASTER
            "flac24bit", AudioQuality.FLAC_24BIT.apiValue, "fl24", "hires", "hi_res", "lossless_24bit" ->
                AudioQuality.FLAC_24BIT
            "flac", "lossless", AudioQuality.FLAC.apiValue, "sq" -> AudioQuality.FLAC
            "320k", "192k", "hq", "high", AudioQuality.HIGH.apiValue -> AudioQuality.HIGH
            "128k", "standard", AudioQuality.STANDARD.apiValue -> AudioQuality.STANDARD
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
        // 金标原样：全档逐档试到 128k
        return (start downTo floor).map { AudioQuality.entries[it] }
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

    /** 客户端平台 → LX-Source 的二字码（lx-source-next 无 QQ/汽水映射，不编造） */
    fun lxPlatformOf(platform: MusicPlatform): String? = when (platform) {
        MusicPlatform.NETEASE -> "wy"
        MusicPlatform.KUGOU -> "kg"
        MusicPlatform.KUWO -> "kw"
        else -> null
    }

    /** 内置夜雨解析的平台码全表，只对自有服务发送，自定义网关仍走旧口径。 */
    fun ownPlatformOf(platform: MusicPlatform): String = when (platform) {
        MusicPlatform.NETEASE -> "wy"
        MusicPlatform.QQ -> "tx"
        MusicPlatform.KUGOU -> "kg"
        MusicPlatform.KUWO -> "kw"
        MusicPlatform.JOOX -> "joox"
        MusicPlatform.FANQIE -> "fanqie"
        MusicPlatform.QISHUI -> "qishui"
        MusicPlatform.BILIBILI -> "bi"
    }

    /** 内置自有协议 yieyu/v1 的平台名，只对自有服务发送；没接通的平台不编造。 */
    fun yieyuPlatformOf(platform: MusicPlatform): String? = when (platform) {
        MusicPlatform.NETEASE -> "netease"
        MusicPlatform.KUWO -> "kuwo"
        MusicPlatform.KUGOU -> "kugou"
        MusicPlatform.BILIBILI -> "bilibili"
        MusicPlatform.QQ -> "qq"
        else -> null
    }

    fun noSearchMessage(platform: MusicPlatform): String =
        "${platform.label}未接入：没有可用的匿名公开搜索接口（实测确认），" +
            "夜雨解析也没有这个平台的映射"
}


// 注意：这两个必须是文件级扩展属性。

/** 客户端五档 → LX-Source 的 quality 词 */
val AudioQuality.qualityWord: String
    get() = when (this) {
        AudioQuality.STANDARD -> "128k"
        AudioQuality.HIGH -> "320k"
        AudioQuality.FLAC -> "flac"
        AudioQuality.FLAC_24BIT -> "flac24bit"
        AudioQuality.MASTER -> "master"
    }

/** 客户端五档 → 自有协议 yieyu/v1 的音质词（服务端内部梯子降档，客户端一请求） */
val AudioQuality.yieyuQualityWord: String
    get() = when (this) {
        AudioQuality.STANDARD -> "standard"
        AudioQuality.HIGH -> "high"
        AudioQuality.FLAC -> "lossless"
        AudioQuality.FLAC_24BIT -> "studio"
        AudioQuality.MASTER -> "studio"
    }

/** 拿不到就降档（网关对缺档一般回非 200 / url 为空） */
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

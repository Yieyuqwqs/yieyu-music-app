package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform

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
            val host = base.substringBefore('/').substringBefore(':')
            base = if (isPrivateHost(host)) "http://$base" else "https://$base"
        }
        val authority = base.substringAfter("://").substringBefore('/')
        if (authority.isBlank() || '@' in authority) return ""
        val host = authority.substringBefore(':')
        val port = authority.substringAfter(':', "")
        if (host.isBlank() || (port.isNotEmpty() && ((port.toIntOrNull() ?: 0) !in 1..65535))) return ""
        base = base.trimEnd('/')
        base = base.replace(Regex("/api/v0/*$", RegexOption.IGNORE_CASE), "")
        return base.trimEnd('/')
    }

    /** 本机/局域网主机（自建网关常见形态）；公网域名哪怕长得像 IP 前缀也不算 */
    fun isPrivateHost(host: String): Boolean {
        val h = host.trim().trim('[', ']').lowercase()
        if (h == "localhost" || h == "::1") return true
        val parts = h.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        return octets[0] == 127 || octets[0] == 10 ||
            (octets[0] == 192 && octets[1] == 168) ||
            (octets[0] == 172 && octets[1] in 16..31)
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

    /** 音频直链统一走 https（实测同样 206） */
    fun toHttps(url: String): String = url.replace(Regex("^http://", RegexOption.IGNORE_CASE), "https://")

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

/** 音源层异常：带上传给 UI 的 code/message */
class SourceError(
    val code: Int,
    override val message: String,
) : Exception(message) {
    val isUnauthorized: Boolean get() = code == CODE_UNAUTHORIZED
    val isNotFound: Boolean get() = code == 404

    private companion object {
        const val CODE_UNAUTHORIZED = 403
    }
}

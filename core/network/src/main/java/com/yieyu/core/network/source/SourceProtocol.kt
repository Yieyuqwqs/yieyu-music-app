package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform

/**
 * 音源的公共协议常量。
 *
 * 分工（这就是本项目的核心约定）：
 * - **搜索 / 联想 / 歌词 / 封面：客户端自己做**（网易云公开接口，见 [NeteaseApi]）
 * - **id → 直链：交给解析服务**（IKUN 系 `POST /app/getUrl`，或自建 LX-Source 网关）
 *
 * 解析服务有两种后端，[ResolveClient] 会自动识别：
 *
 * ```
 * IKUN 系（c.wwwweb.top 这种）：
 *   POST {base}/app/getUrl
 *   body {platform: wyy|qq|kugou|kuwo, musicId, quality, authst}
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

    /** IKUN 系校验卡密：`POST {base}/app/checkAuth {authst}` → `{valid, message}` */
    const val IKUN_CHECK_AUTH_PATH = "/app/checkAuth"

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
        if (base.isEmpty()) return ""
        if (!base.startsWith("http://", true) && !base.startsWith("https://", true)) {
            // 没有协议：带端口的当本机/内网（http），否则走 https
            base = if (Regex(""":\d{2,5}""").containsMatchIn(base) || base.startsWith("192.168.") ||
                base.startsWith("10.") || base.startsWith("127.")
            ) "http://$base" else "https://$base"
        }
        base = base.trimEnd('/')
        base = base.replace(Regex("/api/v0/*$", RegexOption.IGNORE_CASE), "")
        return base.trimEnd('/')
    }

    fun lxUrl(base: String, path: String): String = normalizeBase(base) + LX_PREFIX + path
    fun ikunUrl(base: String): String = normalizeBase(base) + IKUN_PATH
    fun ikunCheckAuthUrl(base: String): String = normalizeBase(base) + IKUN_CHECK_AUTH_PATH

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
            "master", "zhenpin" -> AudioQuality.MASTER
            "flac24bit", "hires", "fl24", "hi_res", "lossless_24bit" -> AudioQuality.FLAC_24BIT
            "flac", "lossless", "sq" -> AudioQuality.FLAC
            "320k", "192k", "hq" -> AudioQuality.HIGH
            "128k", "standard" -> AudioQuality.STANDARD
            else -> fallback
        }

    // ------------------------------------------------------------ 平台映射

    /** 客户端平台 → IKUN 的 platform 字段 */
    fun ikunPlatformOf(platform: MusicPlatform): String? = when (platform) {
        MusicPlatform.NETEASE -> "wyy"
        MusicPlatform.QQ -> "qq"
        MusicPlatform.KUGOU -> "kugou"
        MusicPlatform.KUWO -> "kuwo"
        else -> null
    }

    /** 客户端平台 → LX-Source 的二字码 */
    fun lxPlatformOf(platform: MusicPlatform): String? = when (platform) {
        MusicPlatform.NETEASE -> "wy"
        MusicPlatform.QQ -> "tx"
        MusicPlatform.KUGOU -> "kg"
        MusicPlatform.KUWO -> "kw"
        else -> null
    }

    /** 客户端目前只实现了网易云的搜索（其余平台没有可用的公开搜索接口） */
    fun supportsClientSearch(platform: MusicPlatform): Boolean = platform.searchable

    fun noSearchMessage(platform: MusicPlatform): String =
        "${platform.label} 没有可用的公开搜索接口：搜索在客户端完成，目前只接了网易云（解析仍支持 wyy/qq/kugou/kuwo）"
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

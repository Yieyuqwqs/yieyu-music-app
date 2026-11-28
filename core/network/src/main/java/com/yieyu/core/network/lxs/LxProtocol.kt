package com.yieyu.core.network.lxs

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform

/**
 * LX-Source 网关协议（实测版本 1.1.17，Zxwy 的 Go 实现）。
 *
 * 接口形态（见网关自带的 /doc/）：
 * ```
 * GET  {base}/api/v0/                         源清单（不需要密钥）
 * GET  {base}/api/v0/url/{pt}/{id}/{quality}  取直链 → data 是字符串，ext.qual/expi
 * GET  {base}/api/v0/lrc/{pt}/{id}/           歌词（注意末尾斜杠，否则 301）
 * GET  {base}/api/v0/pic/{pt}/{id}/m          封面
 * GET  {base}/api/v0/mid/{pt}/{id}/           规范化 id（id 不对时用）
 * GET  {base}/api/v1/search/{pt}/{t}/{q}      搜索（t=so 单曲、ly 歌词；pg/sz 分页）
 *     {base}/api/v1/search?pt=&t=so&q=        同样的查询串形式，关键字带特殊字符时更稳
 * ```
 *
 * 鉴权：**`X-Request-Key: <key>`**（网关 WebUI 自己就是这么发的，实测也从这里取），
 * `?key=` 只是「不方便设请求头」时的兜底 —— 所以默认只走请求头，密钥不进 URL、不进日志。
 */
object LxProtocol {

    const val API_PREFIX = "/api/v0"

    /** 成功码：网关两种风格混用（enum 版 0 / http 版 200），都认；**缺失不算成功** */
    fun isSuccess(code: Int?): Boolean = code == 0 || code == 200

    /** 鉴权失败码 */
    const val CODE_UNAUTHORIZED = 403

    /**
     * 归一化用户填的地址：不要尾斜杠、也不要重复的 /api/v0。
     *
     * ```
     * 127.0.0.1:1101            → http://127.0.0.1:1101     （没写协议就补 http）
     * http://h:1101/            → http://h:1101
     * http://h:1101/api/v0      → http://h:1101
     * http://h:1101/api/v0/     → http://h:1101
     * ```
     */
    fun normalizeBase(raw: String): String {
        var base = raw.trim()
        if (base.isEmpty()) return ""
        if (!base.startsWith("http://", ignoreCase = true) && !base.startsWith("https://", ignoreCase = true)) {
            base = "http://$base"
        }
        base = base.trimEnd('/')
        base = base.replace(Regex("/api/v0/*$", RegexOption.IGNORE_CASE), "")
        return base.trimEnd('/')
    }

    /** 拼 v0 接口地址；[path] 必须以 / 开头，如 `/url/wy/123/320k` */
    fun v0(base: String, path: String): String = normalizeBase(base) + API_PREFIX + path

    /** 拼 v1 接口地址 */
    fun v1(base: String, path: String): String = normalizeBase(base) + "/api/v1" + path

    /**
     * 占位音频判定 —— 这是老项目最坑的 bug，必须保住这个防线。
     *
     * 网关解析失败时 `code!=0`，但 **`data` 里依然是一个能播的 http 链接**：
     * `data = "http://127.0.0.1:1101/api/v1/file/er/error.mp3?xxx"`
     * 如果只判断「有没有 http 链接」，就会把这个错误提示音当成歌曲直链交给播放器，
     * 表现是「点了不出声 / 一秒就停」，而且永远不会触发换源。
     */
    private val ERROR_PLACEHOLDER = Regex("""/er{1,2}or\.mp3""", RegexOption.IGNORE_CASE)

    fun isErrorPlaceholder(url: String?): Boolean =
        url.isNullOrBlank() || ERROR_PLACEHOLDER.containsMatchIn(url)

    /** 网关回报的实际音质 → 客户端档位（`hires/fl24` 都算 24bit） */
    fun qualityOf(qual: String?, fallback: AudioQuality): AudioQuality {
        val value = qual?.trim()?.lowercase() ?: return fallback
        return when {
            value == "master" || value == "zhenpin" -> AudioQuality.MASTER
            value == "flac24bit" || value == "hires" || value == "fl24" || value == "hi_res" ->
                AudioQuality.FLAC_24BIT
            value == "flac" || value == "lossless" || value == "sq" -> AudioQuality.FLAC
            value == "320k" || value == "192k" -> AudioQuality.HIGH
            value == "128k" -> AudioQuality.STANDARD
            else -> fallback
        }
    }

    /**
     * 客户端平台 → 网关二字码。
     * 网关 `/api/v0/` 的 source 表才是权威（当前这台：wy/mg/kw/tx 有、kg/bi 是 null），
     * 这里只做「名字映射」，能不能用由网关回答。
     */
    fun sourceOf(platform: MusicPlatform): String? = when (platform) {
        MusicPlatform.NETEASE -> "wy"
        MusicPlatform.QQ -> "tx"
        MusicPlatform.KUGOU -> "kg"
        MusicPlatform.KUWO -> "kw"
        MusicPlatform.JOOX, MusicPlatform.FANQIE, MusicPlatform.QISHUI, MusicPlatform.BILIBILI -> null
    }

    /** 网关不支持的平台给一句人话 */
    fun unsupportedPlatformMessage(platform: MusicPlatform): String =
        "${platform.label} 这个网关还没接（LX-Source 1.1.17 目前只有 wy/kw 能搜、wy/mg/kw/tx 能取流）"
}

/** 网关错误：带上网关自己的 msg，UI 才能显示「为什么」 */
class LxError(
    val code: Int,
    override val message: String,
) : Exception(message) {

    val isUnauthorized: Boolean
        get() = code == LxProtocol.CODE_UNAUTHORIZED

    val isNotFound: Boolean
        get() = code == 404

    val isQualityUnavailable: Boolean
        get() = code == 2
}

/** 客户端的五档 → 网关词汇（放在文件级，任何地方都能用） */
val AudioQuality.lxQuality: String
    get() = when (this) {
        AudioQuality.STANDARD -> "128k"
        AudioQuality.HIGH -> "320k"
        AudioQuality.FLAC -> "flac"
        AudioQuality.FLAC_24BIT -> "flac24bit"
        AudioQuality.MASTER -> "master"
    }

/** 降档链：请求的档拿不到时依次退（网关对缺档回 code=2 + msg=404） */
val AudioQuality.lxFaLadder: List<String>
    get() = when (this) {
        AudioQuality.STANDARD -> listOf("128k")
        AudioQuality.HIGH -> listOf("320k", "128k")
        AudioQuality.FLAC -> listOf("flac", "320k", "128k")
        AudioQuality.FLAC_24BIT -> listOf("flac24bit", "flac", "320k", "128k")
        AudioQuality.MASTER -> listOf("master", "flac24bit", "flac", "320k", "128k")
    }

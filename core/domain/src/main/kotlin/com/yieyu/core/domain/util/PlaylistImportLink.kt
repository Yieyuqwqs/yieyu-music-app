package com.yieyu.core.domain.util

import com.yieyu.core.domain.repository.MusicPlatform

/**
 * 粘贴的歌单链接/分享文案 → (平台, 歌单 id) 的纯解析。
 *
 * 只认网易云与 QQ 两种（本 App 能匿名拿到歌单详情的就这两家，实测见
 * 数据层 PlaylistImportRepositoryImpl 的注释）。解析失败要给人话原因，
 * 不许笼统报「格式错误」——用户粘错的是单曲链接还是别的平台，要说清。
 */
sealed interface PlaylistImportLink {

    /** 已确定平台与 id，可以直接拉详情 */
    data class Parsed(val platform: MusicPlatform, val playlistId: String) : PlaylistImportLink

    /** 纯数字 id：网易云和 QQ 的歌单 id 都是数字，平台要由用户选 */
    data class BareId(val playlistId: String) : PlaylistImportLink

    /**
     * 短链（163cn.tv 等）：id 藏在重定向目标里，纯解析拿不到，
     * 要数据层跟一次跳转再回来解析。只接受已知短链域名。
     */
    data class ShortLink(val platform: MusicPlatform, val url: String) : PlaylistImportLink

    /** 解析不了，[reason] 是给用户看的人话 */
    data class Invalid(val reason: String) : PlaylistImportLink
}

object PlaylistImportLinkParser {

    /** 网易云歌单短链域名（id 藏在重定向目标里） */
    const val NETEASE_SHORT_HOST = "163cn.tv"

    /** 网易云主站域名：歌单链接判定与短链落点校验共用 */
    const val NETEASE_HOST = "music.163.com"

    /** QQ 歌单 id 的 query 参数名：链接解析与拉详情拼 URL 共用 */
    const val QQ_DISSTID_PARAM = "disstid"

    private val URL_REGEX = Regex("""https?://[^\s<>"'，。；、）】]+""")
    private val BARE_ID_REGEX = Regex("""\d{3,20}""")

    fun parse(raw: String): PlaylistImportLink {
        val text = raw.trim()
        if (text.isEmpty()) return PlaylistImportLink.Invalid("先粘贴歌单链接或歌单 ID")

        // 纯 id（整段就是数字）
        if (BARE_ID_REGEX.matches(text)) return PlaylistImportLink.BareId(text)

        // 分享文案里通常混着歌单名等文字，先把 URL 抠出来
        val url = URL_REGEX.find(text)?.value?.trimEnd('.', ',', ')', ']', '}')
            ?: return PlaylistImportLink.Invalid(
                "没找到链接。可以粘贴网易云/QQ 的歌单分享链接，或纯数字歌单 ID",
            )
        return parseUrl(url)
    }

    fun parseUrl(url: String): PlaylistImportLink {
        val lower = url.lowercase()
        val host = hostOf(lower)
            ?: return PlaylistImportLink.Invalid("链接格式不对，检查一下再粘贴")

        return when {
            isHostOrSubdomain(host, NETEASE_SHORT_HOST) ->
                PlaylistImportLink.ShortLink(MusicPlatform.NETEASE, url)

            isHostOrSubdomain(host, NETEASE_HOST) ->
                parseNetease(url, lower)

            host == "y.qq.com" || host.endsWith(".y.qq.com") ||
                host == "c.y.qq.com" || host == "i.y.qq.com" ->
                parseQq(url, lower)

            host.contains("kugou") || host.contains("kuwo") || host.contains("bilibili") ||
                host.contains("joox") ->
                PlaylistImportLink.Invalid("暂只支持导入网易云和 QQ 的歌单，这个链接是其他平台的")

            else -> PlaylistImportLink.Invalid(
                "认不出这个链接。暂只支持网易云（$NETEASE_HOST）和 QQ（y.qq.com）的歌单链接",
            )
        }
    }

    private fun parseNetease(url: String, lower: String): PlaylistImportLink {
        // 单曲/专辑/歌手链接明确拒绝，别拿单曲 id 去查歌单查出个莫名其妙的东西
        if (lower.contains("/song") || lower.contains("song?id")) {
            return PlaylistImportLink.Invalid("这是网易云单曲链接，不是歌单链接")
        }
        if (lower.contains("/album")) {
            return PlaylistImportLink.Invalid("这是网易云专辑链接，不是歌单链接")
        }
        if (lower.contains("/artist")) {
            return PlaylistImportLink.Invalid("这是网易云歌手链接，不是歌单链接")
        }
        // 形态：#/playlist?id=123、/playlist?id=123、/playlist/123、m/playlist?id=123
        val id = queryParam(url, "id")?.takeIf { it.all(Char::isDigit) }
            ?: Regex("""/playlist/(\d+)""").find(lower)?.groupValues?.get(1)
        return if (id.isNullOrBlank()) {
            PlaylistImportLink.Invalid("链接里没找到歌单 ID，确认这是歌单分享链接")
        } else {
            PlaylistImportLink.Parsed(MusicPlatform.NETEASE, id)
        }
    }

    private fun parseQq(url: String, lower: String): PlaylistImportLink {
        if (lower.contains("/song/") || lower.contains("songmid=")) {
            return PlaylistImportLink.Invalid("这是 QQ 单曲链接，不是歌单链接")
        }
        if (lower.contains("/album/") || lower.contains("albummid=")) {
            return PlaylistImportLink.Invalid("这是 QQ 专辑链接，不是歌单链接")
        }
        // 形态：
        // - y.qq.com/n/ryqq/playlist/123456
        // - y.qq.com/n/yqq/playlist/123456.html
        // - i.y.qq.com/n2/m/share/details/taoge.html?id=123456
        // - c.y.qq.com/...?disstid=123456
        val id = Regex("""/playlist/(\d+)""").find(lower)?.groupValues?.get(1)
            ?: queryParam(url, QQ_DISSTID_PARAM)?.takeIf { it.all(Char::isDigit) }
            ?: queryParam(url, "id")?.takeIf { it.all(Char::isDigit) }
        return if (id.isNullOrBlank()) {
            PlaylistImportLink.Invalid("链接里没找到歌单 ID，确认这是歌单分享链接")
        } else {
            PlaylistImportLink.Parsed(MusicPlatform.QQ, id)
        }
    }

    /** host 本身或其子域名都算（数据层跟短链跳转时用同一判据） */
    fun isHostOrSubdomain(host: String?, domain: String): Boolean =
        host != null && (host == domain || host.endsWith(".$domain"))

    private fun hostOf(lowerUrl: String): String? {
        val afterScheme = lowerUrl.substringAfter("://", "")
        if (afterScheme.isEmpty()) return null
        val host = afterScheme.substringBefore('/').substringBefore('?')
            .substringBefore('#').substringBefore(':')
        return host.takeIf { it.contains('.') }
    }

    /** 从 query 与 hash 两段里找参数（网易云老分享链把参数放在 # 后面） */
    private fun queryParam(url: String, name: String): String? {
        val segments = listOf(
            url.substringAfter('?', ""),
            url.substringAfter('#', "").substringAfter('?', ""),
        )
        for (segment in segments) {
            if (segment.isEmpty()) continue
            for (pair in segment.substringBefore('#').split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                if (pair.substring(0, eq).equals(name, ignoreCase = true)) {
                    return pair.substring(eq + 1).substringBefore('#').trim()
                        .takeIf { it.isNotEmpty() }
                }
            }
        }
        return null
    }
}

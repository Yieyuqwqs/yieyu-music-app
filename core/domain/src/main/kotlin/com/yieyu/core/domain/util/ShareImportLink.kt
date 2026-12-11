package com.yieyu.core.domain.util

/**
 * 粘贴/分享进来的文本 → 导入目标的纯解析（歌单链接走既有
 * [PlaylistImportLinkParser]，这里只补「分享单曲」这一类）。
 *
 * 番茄分享的真实形态（2026-12-12 公开实测，见数据层
 * ShareImportRepositoryImpl 注释）：
 * `【音乐《歌名》—歌手】点击链接免费听👉https://m.novelfm.com/s/<短码>/ €口令€ …`
 * 短链 302 到 `m.changdunovel.com/ug-ssr/pages/music-share?book_id=…&share_id=…`，
 * SSR 页里有歌名/歌手/专辑/封面。分享文案里的《歌名》—歌手是页面
 * 拉取失败时的兜底元数据（用户粘贴的原文，不是编的），但优先以页面为准。
 */
sealed interface ShareImportLink {

    /** 番茄单曲分享：[url] 是要拉的公开分享页，文案元数据可为 null */
    data class FanqieSong(
        val url: String,
        val textTitle: String? = null,
        val textArtist: String? = null,
    ) : ShareImportLink

    /** 不是分享单曲，交给歌单链接解析（网易/QQ/酷狗/酷我/哔哩歌单等） */
    data object NotShareSong : ShareImportLink
}

object ShareImportLinkParser {

    /** 番茄分享短链域名 */
    const val FANQIE_SHORT_HOST = "novelfm.com"

    /** 番茄分享落地页域名 */
    const val FANQIE_PAGE_HOST = "changdunovel.com"

    private val URL_REGEX = Regex("""https?://[^\s<>"'，。；、）】]+""")

    /** 【音乐《歌名》—歌手】：破折号可能是 — / - / –，歌手可缺 */
    private val SHARE_TEXT_REGEX = Regex("""【音乐《(.+?)》\s*[—\-–]\s*([^】]+)】""")
    private val SHARE_TEXT_TITLE_ONLY_REGEX = Regex("""【音乐《(.+?)》】""")

    fun parse(raw: String): ShareImportLink {
        val text = raw.trim()
        if (text.isEmpty()) return ShareImportLink.NotShareSong

        val (textTitle, textArtist) = parseShareText(text)
        val url = URL_REGEX.find(text)?.value?.trimEnd('.', ',', ')', ']', '}')
            ?: return ShareImportLink.NotShareSong
        val host = hostOf(url.lowercase()) ?: return ShareImportLink.NotShareSong

        if (!isFanqieHost(host)) return ShareImportLink.NotShareSong

        return ShareImportLink.FanqieSong(
            url = url,
            textTitle = textTitle,
            textArtist = textArtist,
        )
    }

    /** 分享文案里的歌名/歌手；没有文案返回 (null, null) */
    fun parseShareText(text: String): Pair<String?, String?> {
        SHARE_TEXT_REGEX.find(text)?.let { match ->
            val title = match.groupValues[1].trim().takeIf { it.isNotEmpty() }
            val artist = match.groupValues[2].trim().takeIf { it.isNotEmpty() }
            return title to artist
        }
        val title = SHARE_TEXT_TITLE_ONLY_REGEX.find(text)
            ?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
        return title to null
    }

    /** 数据层拉分享页前的域名白名单校验（粘贴/分享进来的 URL 不能乱拉） */
    fun isFanqieHost(host: String?): Boolean =
        PlaylistImportLinkParser.isHostOrSubdomain(host, FANQIE_SHORT_HOST) ||
            PlaylistImportLinkParser.isHostOrSubdomain(host, FANQIE_PAGE_HOST)

    private fun hostOf(lowerUrl: String): String? {
        val afterScheme = lowerUrl.substringAfter("://", "")
        if (afterScheme.isEmpty()) return null
        val host = afterScheme.substringBefore('/').substringBefore('?')
            .substringBefore('#').substringBefore(':')
        return host.takeIf { it.contains('.') }
    }
}

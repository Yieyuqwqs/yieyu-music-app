package com.yieyu.core.domain.util

/** 粘贴/分享进来的文本 → 导入目标的纯解析（歌单链接走既有[PlaylistImportLinkParser]，
 * 这里只补「分享单曲」这一类）。 */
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
    val FANQIE_SHORT_HOST: String get() = SensitiveStrings.fanqieNovelHostSuffix

    /** 番茄分享落地页域名 */
    val FANQIE_PAGE_HOST: String get() = SensitiveStrings.fanqieChangduHostSuffix


    fun parse(raw: String): ShareImportLink {
        val text = raw.trim()
        val (textTitle, textArtist) = parseShareText(text)
        val url = TextScan.firstHttpUrl(text)?.trimEnd('.', ',', ')', ']', '}')
            ?: return ShareImportLink.NotShareSong
        val host = PlaylistImportLinkParser.hostOf(url.lowercase()) ?: return ShareImportLink.NotShareSong

        return listOf(host).filter(::isFanqieHost).firstOrNull()
            ?.let {
                ShareImportLink.FanqieSong(
                    url = url,
                    textTitle = textTitle,
                    textArtist = textArtist,
                )
            } ?: ShareImportLink.NotShareSong
    }

    /**
     * 分享文案里的歌名/歌手；没有文案返回 (null, null)。
     * 形态【音乐《歌名》—歌手】：破折号可能是 — / - / –，歌手可缺。
     * 歌名取最短能让余下成立的一段（可含》），不跨行；歌手止于第一个】。
     */
    fun parseShareText(text: String): Pair<String?, String?> {
        shareTextWithArtist(text)?.let { (title, artist) ->
            return title.trim().takeIf { it.isNotEmpty() } to
                artist.trim().takeIf { it.isNotEmpty() }
        }
        val title = shareTextTitleOnly(text)?.trim()?.takeIf { it.isNotEmpty() }
        return title to null
    }

    private fun shareTextWithArtist(text: String): Pair<String, String>? =
        TextScan.occurrences(text, SHARE_PREFIX).firstNotNullOfOrNull { prefix ->
            val titleStart = prefix + SHARE_PREFIX.length
            val titleEnds = (titleStart + 1 until text.length)
                .takeWhile { !TextScan.isLineTerminator(text[it - 1]) }
                .filter { text[it] == '》' }
            titleEnds.firstNotNullOfOrNull { titleEnd ->
                artistAfterDash(text, titleEnd + 1)
                    ?.let { text.substring(titleStart, titleEnd) to it }
            }
        }

    /** 》之后：空白* 破折号 空白* 歌手】，成立返回歌手原文，否则 null */
    private fun artistAfterDash(text: String, start: Int): String? {
        val dash = TextScan.skipSpaces(text, start)
        text.getOrNull(dash)?.let { listOf(it).filter { c -> c in "—-–" }.firstOrNull() }
            ?: return null
        val artistStart = TextScan.skipSpaces(text, dash + 1)
        val close = text.indexOf('】', artistStart)
        return when {
            close > artistStart -> text.substring(artistStart, close)
            // 破折号后只有空白就收尾：原口径回退一格空白作歌手（trim 后为空）
            close == artistStart && artistStart > dash + 1 -> " "
            else -> null
        }
    }

    private fun shareTextTitleOnly(text: String): String? =
        TextScan.occurrences(text, SHARE_PREFIX).firstNotNullOfOrNull { prefix ->
            val titleStart = prefix + SHARE_PREFIX.length
            (titleStart + 1 until text.length - 1)
                .takeWhile { !TextScan.isLineTerminator(text[it - 1]) }
                .firstOrNull { text[it] == '》' && text[it + 1] == '】' }
                ?.let { text.substring(titleStart, it) }
        }

    private const val SHARE_PREFIX = "【音乐《"

    /** 数据层拉分享页前的域名白名单校验（粘贴/分享进来的 URL 不能乱拉） */
    fun isFanqieHost(host: String?): Boolean =
        PlaylistImportLinkParser.isHostOrSubdomain(host, FANQIE_SHORT_HOST) ||
            PlaylistImportLinkParser.isHostOrSubdomain(host, FANQIE_PAGE_HOST)
}

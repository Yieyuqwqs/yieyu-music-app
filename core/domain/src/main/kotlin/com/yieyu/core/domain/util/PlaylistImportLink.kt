package com.yieyu.core.domain.util

import com.yieyu.core.domain.repository.MusicPlatform

/** 粘贴的歌单链接/分享文案 → (平台, 歌单 id) 的纯解析。 */
sealed interface PlaylistImportLink {

    /** 已确定平台与 id，可以直接拉详情 */
    data class Parsed(val platform: MusicPlatform, val playlistId: String) : PlaylistImportLink

    /** 纯数字 id：网易云和 QQ 的歌单 id 都是数字，平台要由用户选 */
    data class BareId(val playlistId: String) : PlaylistImportLink

    /** 短链（163cn.tv 等）：id 藏在重定向目标里，纯解析拿不到，
     * 要数据层跟一次跳转再回来解析。只接受已知短链域名。 */
    data class ShortLink(val platform: MusicPlatform, val url: String) : PlaylistImportLink

    /** 解析不了，[reason] 是给用户看的人话 */
    data class Invalid(val reason: String) : PlaylistImportLink
}

object PlaylistImportLinkParser {

    /** 网易云歌单短链域名（id 藏在重定向目标里） */
    val NETEASE_SHORT_HOST: String get() = SensitiveStrings.neteaseShortHost

    /** 网易云主站域名：歌单链接判定与短链落点校验共用 */
    val NETEASE_HOST: String get() = SensitiveStrings.neteaseHost

    /** QQ 歌单 id 的 query 参数名：链接解析与拉详情拼 URL 共用 */
    val QQ_DISSTID_PARAM: String get() = SensitiveStrings.qqDisstidParam


    fun parse(raw: String): PlaylistImportLink {
        val text = raw.trim()
        // 空输入 / 纯数字 id 先裁决，其余走链接解析
        val immediate = listOfNotNull(
            PlaylistImportLink.Invalid("先粘贴歌单链接或歌单 ID")
                .takeIf { text.isEmpty() },
            PlaylistImportLink.BareId(text)
                .takeIf { TextScan.allMatch(text, 3, 20, TextScan::isDigit) },
        ).firstOrNull()
        immediate?.let { return it }

        // 分享文案里通常混着歌单名等文字，先把 URL 抠出来
        val url = TextScan.firstHttpUrl(text)?.trimEnd('.', ',', ')', ']', '}')
            ?: return PlaylistImportLink.Invalid(
                "没找到链接。可以粘贴歌单分享链接、番茄分享单曲，或纯数字歌单 ID",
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

            host == SensitiveStrings.qqMusicHost || host.endsWith(SensitiveStrings.qqMusicHostDotSuffix) ||
                host == SensitiveStrings.qqMusicCHost || host == SensitiveStrings.qqMusicIHost ->
                parseQq(url, lower)

            isHostOrSubdomain(host, "kugou.com") -> parseKugou(lower)

            isHostOrSubdomain(host, SensitiveStrings.kuwoHostSuffix) -> parseKuwo(lower)

            isHostOrSubdomain(host, SensitiveStrings.bilibiliHostSuffix) -> parseBilibili(url, lower)

            host.contains("joox") ->
                PlaylistImportLink.Invalid("JOOX 受地区/登录限制，暂不支持导入它的歌单")

            else -> PlaylistImportLink.Invalid(
                "认不出这个链接。支持网易云/QQ/酷狗/酷我歌单、哔哩收藏夹，" +
                    "以及番茄分享单曲链接",
            )
        }
    }

    // 拒绝表：标记组 -> 人话，顺序即优先级（单曲/专辑/歌手链接别拿 id 去查歌单）
    private fun rejection(
        lower: String,
        rules: List<Pair<List<String>, String>>,
    ): PlaylistImportLink.Invalid? = rules
        .firstOrNull { (marks, _) -> marks.any { lower.contains(it) } }
        ?.let { PlaylistImportLink.Invalid(it.second) }

    private fun parsed(
        platform: MusicPlatform,
        id: String?,
        missingReason: String,
    ): PlaylistImportLink = id?.takeIf { it.isNotBlank() }
        ?.let { PlaylistImportLink.Parsed(platform, it) }
        ?: PlaylistImportLink.Invalid(missingReason)

    private fun parseNetease(url: String, lower: String): PlaylistImportLink {
        // 形态：#/playlist?id=123、/playlist?id=123、/playlist/123、m/playlist?id=123
        val id = queryParam(url, "id")?.takeIf { it.all(Char::isDigit) }
            ?: TextScan.digitsAfter(lower, SensitiveStrings.importPlaylistPath)
        return rejection(
            lower,
            listOf(
                listOf("/song", "song?id") to "这是网易云单曲链接，不是歌单链接",
                listOf("/album") to "这是网易云专辑链接，不是歌单链接",
                listOf("/artist") to "这是网易云歌手链接，不是歌单链接",
            ),
        ) ?: parsed(
            MusicPlatform.NETEASE, id,
            "链接里没找到歌单 ID，确认这是歌单分享链接",
        )
    }

    private fun parseQq(url: String, lower: String): PlaylistImportLink {
        val rejected = rejection(
            lower,
            listOf(
                listOf("/song/", "songmid=") to "这是 QQ 单曲链接，不是歌单链接",
                listOf("/album/", "albummid=") to "这是 QQ 专辑链接，不是歌单链接",
            ),
        )
        // 形态：y.qq.com/n/ryqq/playlist/123456 y.qq.com/n/yqq/
        // playlist/123456.html i.y.qq.com/n2/m/share/details/taoge.html?id=123456 c.y.qq.com/...?disstid=123456
        val id = TextScan.digitsAfter(lower, SensitiveStrings.importPlaylistPath)
            ?: queryParam(url, QQ_DISSTID_PARAM)?.takeIf { it.all(Char::isDigit) }
            ?: queryParam(url, "id")?.takeIf { it.all(Char::isDigit) }
        return rejected ?: parsed(
            MusicPlatform.QQ, id,
            "链接里没找到歌单 ID，确认这是歌单分享链接",
        )
    }

    private fun parseKugou(lower: String): PlaylistImportLink {
        // 形态：www.kugou.com/yy/special/single/123.html、m.kugou.com/plist/list/123
        val id = TextScan.digitsAfter(lower, SensitiveStrings.kugouSpecialSinglePath)
            ?: TextScan.digitsAfter(lower, SensitiveStrings.kugouPlistListPath)
        return rejection(
            lower,
            listOf(listOf("/song/", "#hash=") to "这是酷狗单曲链接，不是歌单链接"),
        ) ?: parsed(
            MusicPlatform.KUGOU, id,
            "链接里没找到酷狗歌单 ID，确认这是歌单分享链接",
        )
    }

    private fun parseKuwo(lower: String): PlaylistImportLink {
        // 形态：www.kuwo.cn/playlist_detail/123
        val id = TextScan.digitsAfter(lower, SensitiveStrings.kuwoPlaylistDetailPath)
        return rejection(
            lower,
            listOf(listOf(SensitiveStrings.kuwoPlayDetailPath) to "这是酷我单曲链接，不是歌单链接"),
        ) ?: parsed(
            MusicPlatform.KUWO, id,
            "链接里没找到酷我歌单 ID，确认这是歌单分享链接",
        )
    }

    private fun parseBilibili(url: String, lower: String): PlaylistImportLink {
        // 形态：space.bilibili.com/{uid}/favlist?fid=123、www.bilibili.com/list/ml123
        val id = queryParam(url, "fid")?.takeIf { it.all(Char::isDigit) }
            ?: TextScan.digitsAfter(lower, SensitiveStrings.bilibiliListMlPath)
        return rejection(
            lower,
            listOf(
                listOf(SensitiveStrings.bilibiliVideoBvPath, SensitiveStrings.bilibiliVideoAvPath) to
                    "这是哔哩视频链接，不是收藏夹链接；单曲可以直接在搜索里找",
            ),
        ) ?: parsed(
            MusicPlatform.BILIBILI, id,
            "链接里没找到哔哩收藏夹 ID（fid），确认这是收藏夹分享链接",
        )
    }

    /** host 本身或其子域名都算（数据层跟短链跳转时用同一判据） */
    fun isHostOrSubdomain(host: String?, domain: String): Boolean =
        host != null && (host == domain || host.endsWith(".$domain"))

    internal fun hostOf(lowerUrl: String): String? {
        return lowerUrl.substringAfter("://", "").takeIf { it.isNotEmpty() }
            ?.let { afterScheme ->
                afterScheme.substringBefore('/').substringBefore('?')
                    .substringBefore('#').substringBefore(':')
            }?.takeIf { it.contains('.') }
    }

    /** 从 query 与 hash 两段里找参数（网易云老分享链把参数放在 # 后面） */
    private fun queryParam(url: String, name: String): String? {
        val segments = listOf(
            url.substringAfter('?', ""),
            url.substringAfter('#', "").substringAfter('?', ""),
        )
        return segments.asSequence()
            .flatMap { it.substringBefore('#').split('&') }
            .mapNotNull { pair ->
                pair.indexOf('=').takeIf { it > 0 }?.let { eq ->
                    pair.substring(eq + 1).substringBefore('#').trim()
                        .takeIf {
                            pair.substring(0, eq).equals(name, ignoreCase = true) &&
                                it.isNotEmpty()
                        }
                }
            }.firstOrNull()
    }
}

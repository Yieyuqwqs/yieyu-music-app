package com.yieyu.core.network.source

import com.yieyu.core.domain.model.CommentPage
import com.yieyu.core.domain.model.CommentResult
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongComment
import com.yieyu.core.domain.repository.CommentRepository
import com.yieyu.core.domain.repository.MusicPlatform
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * 歌曲评论（只读）：各平台匿名公开接口直连，走 [PlatformHttp]
 * （登录 cookie 仍按域名白名单注入，匿名也能读，不绕登录/付费、不嵌密钥）。
 *
 * 2026-12-11 匿名实测（每平台少量样本）：
 * - 网易云 `music.163.com/api/v1/resource/comments/R_SO_4_{id}`：200，
 *   hotComments（仅 offset=0）/comments/total/more，offset+limit 分页通。
 * - QQ `c.y.qq.com/base/fcgi-bin/fcg_global_comment_h5.fcg`：topid 必须是
 *   数字 songid（传 songmid 回空列表）；songmid 先经
 *   `fcg_play_single_song.fcg` 匿名换数字 id（或用搜索时存下的 altId），
 *   之后 hot_comment/comment/commenttotal/morecomment，pagenum 分页通。
 * - 酷我 `comment.kuwo.cn/com.s?...&digest=15&sid={id}`：200，
 *   hot_comments/comments/comments_counts，start+count 分页通。
 * - 哔哩 `api.bilibili.com/x/v2/reply?type=1&oid={aid}&sort=2`：首页热门通
 *   （top_replies/replies/page.count）；reply/main 回 -352、pn>1 与 sort=0
 *   回空页、view 换 aid 回 412，所以只接「搜索时存下 aid 的热门首页」，
 *   无 aid（老数据）如实 Unsupported，不猜 aid。
 * - 酷狗：mcomment 回 Access Deny、comment.service 断连，剩下的是要
 *   客户端签名的接口——不伪造签名，如实 Unsupported。
 * - 汽水/JOOX/番茄：无可用匿名公开评论接口，Unsupported。
 */
@Singleton
class CommentProvider @Inject constructor(
    client: okhttp3.OkHttpClient,
    json: Json,
    accountStore: com.yieyu.core.network.account.PlatformAccountStore,
) : CommentRepository {

    private val http = PlatformHttp(client, json, accountStore)

    /** QQ songmid → 数字 songid 换算缓存：一首歌只换一次，不重复打接口 */
    private val qqNumericIds = ConcurrentHashMap<String, String>()

    override suspend fun comments(
        song: Song,
        page: Int,
        pageSize: Int,
    ): CommentResult {
        val pageNo = page.coerceAtLeast(0)
        val size = pageSize.coerceIn(1, 50)
        return try {
            when (song.source) {
                MusicPlatform.NETEASE -> netease(song, pageNo, size)
                MusicPlatform.QQ -> qq(song, pageNo, size)
                MusicPlatform.KUWO -> kuwo(song, pageNo, size)
                MusicPlatform.BILIBILI -> bilibili(song, pageNo, size)
                MusicPlatform.KUGOU -> CommentResult.Unsupported(
                    song.source,
                    "酷狗评论接口匿名实测被拒（Access Deny / 连接关闭），" +
                        "其余形态需要客户端签名，未接入",
                )
                MusicPlatform.QISHUI, MusicPlatform.JOOX, MusicPlatform.FANQIE ->
                    CommentResult.Unsupported(
                        song.source,
                        "${song.source.label}没有可用的匿名公开评论接口，未接入",
                    )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SourceError) {
            CommentResult.Failure(e.message)
        } catch (e: Exception) {
            CommentResult.Failure(e.message ?: "${song.source.label}评论加载失败")
        }
    }

    private suspend fun netease(song: Song, page: Int, pageSize: Int): CommentResult {
        val root = http.getJsonObject(
            "https://music.163.com/api/v1/resource/comments/" +
                "R_SO_4_${PlatformHttp.encode(song.id.trim())}" +
                "?limit=$pageSize&offset=${page.toLong() * pageSize}",
            song.source.label,
            headers = mapOf("Referer" to "https://music.163.com/"),
        ) ?: throw SourceError(502, "网易云评论返回的不是 JSON")
        return parseNeteaseComments(root).toResult()
    }

    private suspend fun qq(song: Song, page: Int, pageSize: Int): CommentResult {
        val numericId = qqNumericId(song)
            ?: throw SourceError(502, "QQ音乐歌曲 id 换算失败，评论暂时打不开")
        val root = http.getJsonObject(
            "https://c.y.qq.com/base/fcgi-bin/fcg_global_comment_h5.fcg" +
                "?biztype=1&topid=${PlatformHttp.encode(numericId)}" +
                "&cmd=8&needmusiccrit=0&pagenum=$page&pagesize=$pageSize" +
                "&format=json&cid=205360772&reqtype=2",
            song.source.label,
            headers = mapOf("Referer" to "https://y.qq.com/"),
        ) ?: throw SourceError(502, "QQ音乐评论返回的不是 JSON")
        return parseQqComments(root).toResult()
    }

    /**
     * QQ 评论的 topid 是数字 songid，歌曲 id 是 songmid——两种形态不能混用。
     * 搜索时存下的 altId 优先；没有就匿名换算一次并缓存。
     */
    private suspend fun qqNumericId(song: Song): String? {
        song.platformAltId?.takeIf { it.isNotBlank() && it != "0" }?.let { return it }
        val mid = song.id.trim()
        qqNumericIds[mid]?.let { return it }
        val root = http.getJsonObject(
            "https://c.y.qq.com/v8/fcg-bin/fcg_play_single_song.fcg" +
                "?songmid=${PlatformHttp.encode(mid)}&tpl=yqq_song_detail&format=json",
            song.source.label,
            headers = mapOf("Referer" to "https://y.qq.com/"),
        ) ?: return null
        val numericId = parseQqNumericId(root, mid) ?: return null
        qqNumericIds[mid] = numericId
        return numericId
    }

    private suspend fun kuwo(song: Song, page: Int, pageSize: Int): CommentResult {
        val sid = song.id.trim().removePrefix("MUSIC_")
        val root = http.getJsonObject(
            "https://comment.kuwo.cn/com.s?f=web&type=get_comment&aapiver=1" +
                "&prod=kwplayer_ar_9.2.2.1&digest=15&sid=${PlatformHttp.encode(sid)}" +
                "&start=${page.toLong() * pageSize}&msgflag=1&count=$pageSize" +
                "&newver=3&uid=0",
            song.source.label,
            headers = mapOf("Referer" to "https://www.kuwo.cn/"),
        ) ?: throw SourceError(502, "酷我评论返回的不是 JSON")
        return parseKuwoComments(root, page, pageSize).toResult()
    }

    private suspend fun bilibili(song: Song, page: Int, pageSize: Int): CommentResult {
        val aid = song.platformAltId?.takeIf { it.isNotBlank() && it != "0" }
            ?: return CommentResult.Unsupported(
                song.source,
                "这首哔哩歌曲没有保存 aid（旧数据），评论接口需要 aid；" +
                    "重新搜索这首歌后即可查看",
            )
        // 实测只有热门首页可读（pn>1 回空页），hasMore 恒 false，
        // UI 不会再请求下一页；真被请求到就如实回空，不重复首页冒充新页
        if (page > 0) return CommentResult.Empty()
        val root = http.getJsonObject(
            "https://api.bilibili.com/x/v2/reply?type=1" +
                "&oid=${PlatformHttp.encode(aid)}&pn=1&ps=$pageSize&sort=2",
            song.source.label,
            headers = mapOf(
                // 移动端 UA 实测回错误页，与搜索同一讲究
                "User-Agent" to
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
                "Referer" to "https://www.bilibili.com/video/${song.id.trim()}",
            ),
        ) ?: throw SourceError(502, "哔哩哔哩评论返回的不是 JSON")
        return parseBilibiliComments(root).toResult()
    }

    private fun CommentPage.toResult(): CommentResult =
        if (isEmpty) CommentResult.Empty(total) else CommentResult.Page(this)
}

// ---------------------------------------------------------------------------
// 纯函数解析（单测直接喂实测样本截断构造的 JSON）
// 业务码非成功抛 SourceError：被风控/被拒不能伪装成「没有评论」。
// ---------------------------------------------------------------------------

internal fun parseNeteaseComments(root: JsonObject): CommentPage {
    val code = root.int("code")
    if (code != null && code != 200) {
        throw SourceError(code.coerceIn(100, 599), "网易云评论接口返回 code=$code")
    }
    fun item(element: Any?, isHot: Boolean): SongComment? {
        val obj = element as? JsonObject ?: return null
        val user = obj["user"] as? JsonObject
        return songComment(
            id = obj.str("commentId"),
            nickname = user?.str("nickname"),
            avatarUrl = user?.str("avatarUrl"),
            content = obj.str("content"),
            timeMs = epochMs(obj.long("time")),
            likeCount = obj.long("likedCount") ?: 0L,
            isHot = isHot,
        )
    }
    val hot = (objects(root, "topComments") + objects(root, "hotComments"))
        .mapNotNull { item(it, isHot = true) }
        .distinctBy { it.id }
    val comments = objects(root, "comments").mapNotNull { item(it, isHot = false) }
    return CommentPage(
        hot = hot,
        comments = comments,
        total = (root.long("total") ?: 0L).coerceAtLeast(0L),
        hasMore = root.bool("more") == true,
    )
}

internal fun parseQqComments(root: JsonObject): CommentPage {
    val code = root.int("code")
    if (code != null && code != 0) {
        throw SourceError(502, "QQ音乐评论接口返回 code=$code")
    }
    fun item(element: JsonObject, isHot: Boolean): SongComment? = songComment(
        id = element.str("commentid"),
        nickname = element.str("nick"),
        avatarUrl = element.str("avatarurl"),
        content = element.str("rootcommentcontent"),
        timeMs = epochMs(element.long("time")),
        likeCount = element.long("praisenum") ?: 0L,
        isHot = isHot,
    )
    val hotSection = root["hot_comment"] as? JsonObject
    val latestSection = root["comment"] as? JsonObject
    return CommentPage(
        hot = objects(hotSection, "commentlist")
            .mapNotNull { item(it, isHot = true) }
            .distinctBy { it.id },
        comments = objects(latestSection, "commentlist")
            .mapNotNull { item(it, isHot = false) },
        total = (latestSection?.long("commenttotal") ?: 0L).coerceAtLeast(0L),
        hasMore = root.int("morecomment") == 1,
    )
}

/** songmid → 数字 songid；回的 mid 与请求不一致就不认，避免串歌 */
internal fun parseQqNumericId(root: JsonObject, expectedMid: String): String? {
    if ((root.int("code") ?: 0) != 0) return null
    val first = (root["data"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
    if (first.str("mid") != expectedMid) return null
    return first.str("id")?.takeIf { it != "0" }
}

internal fun parseKuwoComments(root: JsonObject, page: Int, pageSize: Int): CommentPage {
    val code = root.str("code")
    if (code != null && code != "200") {
        throw SourceError(502, "酷我评论接口返回 code=$code")
    }
    fun item(element: JsonObject, isHot: Boolean): SongComment? = songComment(
        id = element.str("id"),
        nickname = element.str("u_name"),
        avatarUrl = element.str("u_pic"),
        content = element.str("msg"),
        timeMs = epochMs(element.long("time")),
        likeCount = element.long("like_num") ?: 0L,
        isHot = isHot,
    )
    val total = (root.long("comments_counts") ?: 0L).coerceAtLeast(0L)
    val comments = objects(root, "comments").mapNotNull { item(it, isHot = false) }
    val fetched = page.toLong() * pageSize + comments.size
    return CommentPage(
        hot = (objects(root, "top_comments") + objects(root, "hot_comments"))
            .mapNotNull { item(it, isHot = true) }
            .distinctBy { it.id },
        comments = comments,
        total = total,
        hasMore = comments.isNotEmpty() && fetched < total,
    )
}

internal fun parseBilibiliComments(root: JsonObject): CommentPage {
    val code = root.int("code")
    if (code != null && code != 0) {
        throw SourceError(502, "哔哩哔哩评论被拒（code=$code），稍后再试")
    }
    val data = root["data"] as? JsonObject
        ?: throw SourceError(502, "哔哩哔哩评论返回缺少 data")
    fun item(element: JsonObject): SongComment? {
        val member = element["member"] as? JsonObject
        val content = element["content"] as? JsonObject
        return songComment(
            id = element.str("rpid_str") ?: element.str("rpid"),
            nickname = member?.str("uname"),
            avatarUrl = member?.str("avatar"),
            content = content?.str("message"),
            timeMs = epochMs(element.long("ctime")),
            likeCount = element.long("like") ?: 0L,
            isHot = true,
        )
    }
    val total = ((data["page"] as? JsonObject)?.long("count") ?: 0L).coerceAtLeast(0L)
    return CommentPage(
        // sort=2 是热门排序：置顶 + 热门就是这一页的全部
        hot = (objects(data, "top_replies") + objects(data, "replies"))
            .mapNotNull { item(it) }
            .distinctBy { it.id },
        comments = emptyList(),
        total = total,
        hasMore = false,
        note = "哔哩匿名接口仅返回热门评论，暂无最新评论分页",
    )
}

// ---------------------------------------------------------------------------
// 归一：所有平台共用同一套规则，不在各解析器里各写一份特判
// ---------------------------------------------------------------------------

private fun objects(root: JsonObject?, key: String): List<JsonObject> =
    ((root?.get(key)) as? JsonArray)
        ?.mapNotNull { it as? JsonObject }
        .orEmpty()

/** 内容为空（纯表情/贴纸等）的不展示；昵称缺失如实标未知，不编造 */
private fun songComment(
    id: String?,
    nickname: String?,
    avatarUrl: String?,
    content: String?,
    timeMs: Long,
    likeCount: Long,
    isHot: Boolean,
): SongComment? {
    val text = content?.trim()?.take(MAX_CONTENT_CHARS)?.takeIf { it.isNotEmpty() }
        ?: return null
    val name = nickname?.trim()?.takeIf { it.isNotEmpty() } ?: "未知用户"
    return SongComment(
        id = id?.trim()?.takeIf { it.isNotEmpty() }
            ?: "$name-$timeMs-${text.hashCode()}",
        nickname = name,
        avatarUrl = httpsAvatar(avatarUrl),
        content = text,
        timeMs = timeMs.coerceAtLeast(0L),
        likeCount = likeCount.coerceAtLeast(0L),
        isHot = isHot,
    )
}

/** 头像只走 https：协议相对/http 升级，其余形态（data:/javascript: 等）一律丢弃 */
internal fun httpsAvatar(raw: String?): String? {
    val url = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val upgraded = when {
        url.startsWith("//") -> "https:$url"
        url.startsWith("http://", ignoreCase = true) ->
            "https://" + url.substring("http://".length)
        url.startsWith("https://", ignoreCase = true) -> url
        else -> return null
    }
    return upgraded.takeIf { SourceProtocol.isValidHttpUrl(it) }
}

/** 秒/毫秒统一成毫秒：1e11 以下按秒（2286 年前都成立），以上按毫秒 */
internal fun epochMs(raw: Long?): Long = when {
    raw == null || raw <= 0L -> 0L
    raw < 100_000_000_000L -> raw * 1000L
    else -> raw
}

private const val MAX_CONTENT_CHARS = 2000

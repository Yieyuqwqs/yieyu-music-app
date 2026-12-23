package com.yieyu.core.network.source

import com.yieyu.core.domain.model.CommentImage
import com.yieyu.core.domain.model.CommentPage
import com.yieyu.core.domain.model.CommentResult
import com.yieyu.core.domain.model.CommentWriteResult
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongComment
import com.yieyu.core.domain.repository.COMMENT_IMAGE_PLATFORMS
import com.yieyu.core.domain.repository.COMMENT_LIKE_PLATFORMS
import com.yieyu.core.domain.repository.COMMENT_POST_PLATFORMS
import com.yieyu.core.domain.repository.CommentRepository
import com.yieyu.core.domain.repository.CredentialPurpose
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.PlatformAccountState
import com.yieyu.core.network.account.CookieHeaders
import com.yieyu.core.domain.util.SensitiveStrings
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** 歌曲评论：读走各平台匿名公开接口（登录 cookie 按域名白名单注入，匿名也能读）；
 * 写（发评论/点赞/带图）只在用户点击时用其本人登录态，形态均经抓包/匿名探活实证
 * （哔哩 reply 回 -101、网易云明文 api 回 301、QQ comment cmd=1/praise 回 1000、
 * 酷我网页版 JS 的 click_like 匿名回 603），不绕登录、不嵌密钥。 */
@Singleton
class CommentProvider @Inject constructor(
    client: okhttp3.OkHttpClient,
    private val json: Json,
    private val accountStore: com.yieyu.core.network.account.PlatformAccountStore,
) : CommentRepository {

    private val http = PlatformHttp(client, json, accountStore)

    /** 写路径专用：用途 POST_COMMENT 不受同步/解析两开关门控（用户主动动作） */
    private val writeHttp = PlatformHttp(
        client, json, accountStore,
        credentialPurpose = CredentialPurpose.POST_COMMENT,
    )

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

    override suspend fun postComment(
        song: Song,
        text: String,
        image: CommentImage?,
    ): CommentWriteResult {
        val content = text.trim()
        val invalid = listOfNotNull(
            CommentWriteResult.Failure("评论内容不能为空")
                .takeIf { content.isEmpty() && image == null },
            CommentWriteResult.Failure("评论太长了（最多 $MAX_POST_CHARS 字）")
                .takeIf { content.length > MAX_POST_CHARS },
            CommentWriteResult.Failure("图片太大了（最多 10MB）")
                .takeIf { (image?.bytes?.size ?: 0) > MAX_IMAGE_BYTES },
        ).firstOrNull()
        return invalid ?: writeGuard(song, image, COMMENT_POST_PLATFORMS) ?: try {
            when (song.source) {
                MusicPlatform.NETEASE -> postNetease(song, content)
                MusicPlatform.QQ -> postQq(song, content)
                MusicPlatform.BILIBILI -> postBilibili(song, content, image)
                else -> CommentWriteResult.Unsupported(
                    song.source, writeUnsupportedReason(song.source),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SourceError) {
            CommentWriteResult.Failure(e.message)
        } catch (e: Exception) {
            CommentWriteResult.Failure(e.message ?: "${song.source.label}评论发送失败")
        }
    }

    override suspend fun likeComment(
        song: Song,
        commentId: String,
        like: Boolean,
    ): CommentWriteResult {
        return writeGuard(song, image = null, COMMENT_LIKE_PLATFORMS) ?: try {
            when (song.source) {
                MusicPlatform.NETEASE -> likeNetease(song, commentId, like)
                MusicPlatform.QQ -> likeQq(song, commentId, like)
                MusicPlatform.KUWO -> likeKuwo(song, commentId, like)
                MusicPlatform.BILIBILI -> likeBilibili(song, commentId, like)
                else -> CommentWriteResult.Unsupported(
                    song.source, writeUnsupportedReason(song.source),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SourceError) {
            CommentWriteResult.Failure(e.message)
        } catch (e: Exception) {
            CommentWriteResult.Failure(e.message ?: "${song.source.label}点赞失败")
        }
    }

    /** 写前守卫：平台不支持/带图不支持/未登录/空内容超长先拦下，不发请求。
     * 返回 null 才继续真发。 */
    private fun writeGuard(
        song: Song,
        image: CommentImage?,
        platforms: Set<MusicPlatform>,
    ): CommentWriteResult? =
        listOfNotNull(
            CommentWriteResult.Unsupported(
                song.source, writeUnsupportedReason(song.source),
            ).takeIf { song.source !in platforms },
            CommentWriteResult.Unsupported(
                song.source,
                "${song.source.label}图片评论形态未实证，暂只能发文字",
            ).takeIf { image != null && song.source !in COMMENT_IMAGE_PLATFORMS },
            CommentWriteResult.NotLoggedIn(song.source).takeIf {
                accountStore.account(song.source).state !=
                    PlatformAccountState.LOGGED_IN
            },
        ).firstOrNull()

    private fun writeUnsupportedReason(platform: MusicPlatform): String =
        when (platform) {
            MusicPlatform.KUWO ->
                "酷我发评论接口形态未实证（候选 type 探活与乱写同回 600），" +
                    "暂只能看和点赞"
            else ->
                "${platform.label}发评论/点赞接口形态未实证，未接入（评论仍可只读）"
        }

    private fun csrfOf(platform: MusicPlatform, field: String): String? =
        CookieHeaders.value(accountStore.cookie(platform), field)
            ?.takeIf { it.isNotBlank() }


    /** QQ 登录 uin：存档优先，缺了从 cookie 的 uin 字段取（去掉 o 前缀） */
    private fun qqUin(): String? =
        accountStore.extra(MusicPlatform.QQ, "uin")
            ?.takeIf { it.isNotBlank() }
            ?: CookieHeaders.value(accountStore.cookie(MusicPlatform.QQ), "uin")
                ?.removePrefix("o")?.takeIf { it.isNotBlank() }

    /** QQ g_tk：p_skey/skey 的公开哈希形态，cookie 里没有就回 5381 让服务端判 */
    private fun qqGtk(): Long {
        val cookie = accountStore.cookie(MusicPlatform.QQ)
        val key = listOf("p_skey", "skey")
            .firstNotNullOfOrNull { CookieHeaders.value(cookie, it) }
        return qqGtkHash(key)
    }

    private suspend fun postQq(song: Song, content: String): CommentWriteResult {
        val numericId = qqNumericId(song)
            ?: return CommentWriteResult.Failure("QQ音乐歌曲 id 换算失败，评论暂时发不出")
        val uin = qqUin()
            ?: return CommentWriteResult.Failure(
                "QQ登录信息不完整（缺 uin），请重新登录QQ音乐",
            )
        val root = writeHttp.getJsonObject(
            SensitiveStrings.cYQqBaseFcgiGlobalCommentH5 +
                "?" + qqPostQuery(numericId, uin, qqGtk(), content),
            song.source.label,
            headers = mapOf("Referer" to SensitiveStrings.qqOrigin),
        ) ?: throw SourceError(502, "QQ音乐评论发送返回的不是 JSON")
        return parseQqWrite(root, "评论发送")
    }

    private suspend fun likeQq(
        song: Song,
        commentId: String,
        like: Boolean,
    ): CommentWriteResult {
        val uin = qqUin()
            ?: return CommentWriteResult.Failure(
                "QQ登录信息不完整（缺 uin），请重新登录QQ音乐",
            )
        val root = writeHttp.getJsonObject(
            SensitiveStrings.cYQqBaseFcgiGlobalCommentPraiseH5 +
                "?" + qqLikeQuery(commentId, uin, qqGtk(), like),
            song.source.label,
            headers = mapOf("Referer" to SensitiveStrings.qqOrigin),
        ) ?: throw SourceError(502, "QQ音乐点赞返回的不是 JSON")
        return parseQqWrite(root, "点赞")
    }

    /** 酷我点赞：网页版 JS 抓包形态 click_like/cancel_like，uid 从登录 cookie 取，
     * 取不到传 0 让服务端判（匿名探活回 603 登录过期，不假成功） */
    private suspend fun likeKuwo(
        song: Song,
        commentId: String,
        like: Boolean,
    ): CommentWriteResult {
        val cookie = accountStore.cookie(MusicPlatform.KUWO)
        val uid = listOf("uid", "userid")
            .firstNotNullOfOrNull { CookieHeaders.value(cookie, it) }
            ?.takeIf { it.isNotBlank() } ?: "0"
        val root = writeHttp.getJsonObject(
            SensitiveStrings.commentKuwo + "?" + kuwoLikeQuery(
                sid = song.id.trim().removePrefix("MUSIC_"),
                commentId = commentId,
                uid = uid,
                like = like,
            ),
            song.source.label,
            headers = mapOf("Referer" to SensitiveStrings.kuwoOrigin),
        ) ?: throw SourceError(502, "酷我点赞返回的不是 JSON")
        return parseKuwoWrite(root, "点赞")
    }

    private suspend fun postNetease(song: Song, content: String): CommentWriteResult {
        val csrf = csrfOf(MusicPlatform.NETEASE, SensitiveStrings.neteaseCsrfField)
        val url = SensitiveStrings.music163ResourceCommentsAdd +
            csrf?.let { "?csrf_token=${PlatformHttp.encode(it)}" }.orEmpty()
        val root = writeHttp.postText(
            url,
            song.source.label,
            body = neteasePostForm(song.id.trim(), content),
            contentType = FORM_CONTENT_TYPE,
            headers = mapOf("Referer" to SensitiveStrings.neteaseOriginSlash),
        ).let { PlatformHttp.parseJsonObject(it, json) }
            ?: throw SourceError(502, "网易云评论发送返回的不是 JSON")
        return parseNeteaseWrite(root, "评论发送")
    }

    private suspend fun likeNetease(
        song: Song,
        commentId: String,
        like: Boolean,
    ): CommentWriteResult {
        val csrf = csrfOf(MusicPlatform.NETEASE, SensitiveStrings.neteaseCsrfField)
        val url = SensitiveStrings.music163CommentLike +
            csrf?.let { "?csrf_token=${PlatformHttp.encode(it)}" }.orEmpty()
        val root = writeHttp.postText(
            url,
            song.source.label,
            body = neteaseLikeForm(song.id.trim(), commentId, like),
            contentType = FORM_CONTENT_TYPE,
            headers = mapOf("Referer" to SensitiveStrings.neteaseOriginSlash),
        ).let { PlatformHttp.parseJsonObject(it, json) }
            ?: throw SourceError(502, "网易云点赞返回的不是 JSON")
        return parseNeteaseWrite(root, "点赞")
    }

    private suspend fun postBilibili(
        song: Song,
        content: String,
        image: CommentImage?,
    ): CommentWriteResult {
        val aid = bilibiliAid(song) ?: return CommentWriteResult.Unsupported(
            song.source,
            "这首哔哩歌曲没有保存 aid（旧数据），重新搜索这首歌后即可评论",
        )
        val csrf = csrfOf(MusicPlatform.BILIBILI, SensitiveStrings.bilibiliJctField)
            ?: return CommentWriteResult.Failure(
                "哔哩登录信息不完整（缺 csrf），请重新登录哔哩",
            )
        val picture = image?.let { uploadBilibiliImage(song, it, csrf) }
        val root = writeHttp.postText(
            SensitiveStrings.bilibiliReplyAdd,
            song.source.label,
            body = bilibiliPostForm(aid, content, csrf, picture),
            contentType = FORM_CONTENT_TYPE,
            headers = bilibiliWriteHeaders(song),
        ).let { PlatformHttp.parseJsonObject(it, json) }
            ?: throw SourceError(502, "哔哩评论发送返回的不是 JSON")
        return parseBilibiliWrite(root, "评论发送")
    }

    private suspend fun likeBilibili(
        song: Song,
        commentId: String,
        like: Boolean,
    ): CommentWriteResult {
        val aid = bilibiliAid(song) ?: return CommentWriteResult.Unsupported(
            song.source,
            "这首哔哩歌曲没有保存 aid（旧数据），重新搜索这首歌后即可点赞",
        )
        val csrf = csrfOf(MusicPlatform.BILIBILI, SensitiveStrings.bilibiliJctField)
            ?: return CommentWriteResult.Failure(
                "哔哩登录信息不完整（缺 csrf），请重新登录哔哩",
            )
        val root = writeHttp.postText(
            SensitiveStrings.bilibiliReplyAction,
            song.source.label,
            body = bilibiliLikeForm(aid, commentId, like, csrf),
            contentType = FORM_CONTENT_TYPE,
            headers = bilibiliWriteHeaders(song),
        ).let { PlatformHttp.parseJsonObject(it, json) }
            ?: throw SourceError(502, "哔哩点赞返回的不是 JSON")
        return parseBilibiliWrite(root, "点赞")
    }

    /** 哔哩带图先传图拿 url/宽高（upload_bfs，jpg/png/gif），失败如实抛不带图硬发 */
    private suspend fun uploadBilibiliImage(
        song: Song,
        image: CommentImage,
        csrf: String,
    ): BilibiliPicture {
        val root = writeHttp.postMultipartText(
            SensitiveStrings.bilibiliUploadBfs,
            song.source.label,
            fields = mapOf(
                "category" to "daily",
                "biz" to "new_dyn",
                "csrf" to csrf,
            ),
            fileField = "file_up",
            fileName = image.fileName,
            mimeType = image.mimeType,
            fileBytes = image.bytes,
            headers = bilibiliWriteHeaders(song),
        ).let { PlatformHttp.parseJsonObject(it, json) }
            ?: throw SourceError(502, "哔哩图片上传返回的不是 JSON")
        return parseBilibiliUpload(root, image.bytes.size)
            ?: throw SourceError(
                502,
                "哔哩图片上传被拒（code=${root.int("code")} " +
                    "${root.str("message").orEmpty()}），图片未发送",
            )
    }

    private fun bilibiliAid(song: Song): String? =
        song.platformAltId?.takeIf { it.isNotBlank() && it != "0" }

    private fun bilibiliWriteHeaders(song: Song): Map<String, String> = mapOf(
        "User-Agent" to SensitiveStrings.desktopChromeUserAgent,
        "Referer" to "${SensitiveStrings.bilibiliVideo}${song.id.trim()}",
    )

    private suspend fun netease(song: Song, page: Int, pageSize: Int): CommentResult {
        val root = http.getJsonObject(
            SensitiveStrings.music163ResourceComments +
                "R_SO_4_${PlatformHttp.encode(song.id.trim())}" +
                "?limit=$pageSize&offset=${page.toLong() * pageSize}",
            song.source.label,
            headers = mapOf("Referer" to SensitiveStrings.neteaseOriginSlash),
        ) ?: throw SourceError(502, "网易云评论返回的不是 JSON")
        return parseNeteaseComments(root).toResult()
    }

    private suspend fun qq(song: Song, page: Int, pageSize: Int): CommentResult {
        val numericId = qqNumericId(song)
            ?: throw SourceError(502, "QQ音乐歌曲 id 换算失败，评论暂时打不开")
        val root = http.getJsonObject(
            SensitiveStrings.cYQqBaseFcgiGlobalCommentH5 +
                "?biztype=1&topid=${PlatformHttp.encode(numericId)}" +
                "&cmd=8&needmusiccrit=0&pagenum=$page&pagesize=$pageSize" +
                "&format=json&cid=205360772&reqtype=2",
            song.source.label,
            headers = mapOf("Referer" to SensitiveStrings.qqOrigin),
        ) ?: throw SourceError(502, "QQ音乐评论返回的不是 JSON")
        return parseQqComments(root).toResult()
    }

    /** QQ 评论的 topid 是数字 songid，歌曲 id 是 songmid——两种形态不能混用。搜索时存
     * 下的 altId 优先；没有就匿名换算一次并缓存。 */
    private suspend fun qqNumericId(song: Song): String? {
        song.platformAltId?.takeIf { it.isNotBlank() && it != "0" }?.let { return it }
        val mid = song.id.trim()
        qqNumericIds[mid]?.let { return it }
        val root = http.getJsonObject(
            SensitiveStrings.cYQqV8PlaySingleSong +
                "?songmid=${PlatformHttp.encode(mid)}&tpl=yqq_song_detail&format=json",
            song.source.label,
            headers = mapOf("Referer" to SensitiveStrings.qqOrigin),
        ) ?: return null
        val numericId = parseQqNumericId(root, mid) ?: return null
        qqNumericIds[mid] = numericId
        return numericId
    }

    private suspend fun kuwo(song: Song, page: Int, pageSize: Int): CommentResult {
        val sid = song.id.trim().removePrefix("MUSIC_")
        val root = http.getJsonObject(
            "${SensitiveStrings.commentKuwo}?f=web&type=get_comment&aapiver=1" +
                "&prod=kwplayer_ar_9.2.2.1&digest=15&sid=${PlatformHttp.encode(sid)}" +
                "&start=${page.toLong() * pageSize}&msgflag=1&count=$pageSize" +
                "&newver=3&uid=0",
            song.source.label,
            headers = mapOf("Referer" to SensitiveStrings.kuwoOrigin),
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
        page.takeIf { it <= 0 } ?: return CommentResult.Empty()
        val root = http.getJsonObject(
            "${SensitiveStrings.bilibiliReply}?type=1" +
                "&oid=${PlatformHttp.encode(aid)}&pn=1&ps=$pageSize&sort=2",
            song.source.label,
            headers = mapOf(
                // 移动端 UA 实测回错误页，与搜索同一讲究
                "User-Agent" to
                    SensitiveStrings.desktopChromeUserAgent,
                "Referer" to "${SensitiveStrings.bilibiliVideo}${song.id.trim()}",
            ),
        ) ?: throw SourceError(502, "哔哩哔哩评论返回的不是 JSON")
        return parseBilibiliComments(root).toResult()
    }

    private fun CommentPage.toResult(): CommentResult =
        listOfNotNull(
            CommentResult.Empty(total).takeIf { isEmpty },
            CommentResult.Page(this),
        ).first()
}

// 纯函数解析（单测直接喂实测样本截断构造的 JSON）业务码非成功抛 SourceError：
// 被风控/被拒不能伪装成「没有评论」。

/** 评论业务码门：非成功码抛错，不伪装成「没有评论」 */
private fun <T> T?.ensureCommentCode(success: T, error: (T) -> SourceError) {
    this?.takeIf { it != success }?.let { throw error(it) }
}

internal fun parseNeteaseComments(root: JsonObject): CommentPage {
    root.int("code").ensureCommentCode(200) { code ->
        SourceError(code.coerceIn(100, 599), "网易云评论接口返回 code=$code")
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
            liked = obj.bool("liked") == true,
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
    root.int("code").ensureCommentCode(0) { code ->
        SourceError(502, "QQ音乐评论接口返回 code=$code")
    }
    fun item(element: JsonObject, isHot: Boolean): SongComment? = songComment(
        id = element.str("commentid"),
        nickname = element.str("nick"),
        avatarUrl = element.str("avatarurl"),
        content = element.str("rootcommentcontent"),
        timeMs = epochMs(element.long("time")),
        likeCount = element.long("praisenum") ?: 0L,
        isHot = isHot,
        // ispraise：登录态下当前账号是否已赞
        liked = element.int("ispraise") == 1,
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
    val first = ((root["data"] as? JsonArray)?.firstOrNull() as? JsonObject)
        ?.takeIf {
            (root.int("code") ?: 0) == 0 && it.str("mid") == expectedMid
        } ?: return null
    return first.str("id")?.takeIf { it != "0" }
}

internal fun parseKuwoComments(root: JsonObject, page: Int, pageSize: Int): CommentPage {
    root.str("code").ensureCommentCode("200") { code ->
        SourceError(502, "酷我评论接口返回 code=$code")
    }
    fun item(element: JsonObject, isHot: Boolean): SongComment? = songComment(
        id = element.str("id"),
        nickname = element.str("u_name"),
        avatarUrl = element.str("u_pic"),
        content = element.str("msg"),
        timeMs = epochMs(element.long("time")),
        likeCount = element.long("like_num") ?: 0L,
        isHot = isHot,
        // is_like 实测是 "true"/"false" 字符串
        liked = element.str("is_like") == "true",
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
    root.int("code").ensureCommentCode(0) { code ->
        SourceError(502, "哔哩哔哩评论被拒（code=$code），稍后再试")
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
            // action：0 未操作 1 已赞 2 已踩（登录态下才有值）
            liked = element.int("action") == 1,
            imageUrls = objects(content, "pictures")
                .mapNotNull { httpsAvatar(it.str("img_src")) },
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

// 归一：所有平台共用同一套规则，不在各解析器里各写一份特判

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
    liked: Boolean = false,
    imageUrls: List<String> = emptyList(),
): SongComment? {
    // 纯图片评论正文可为空，有图就展示；文图皆空（纯表情/贴纸）不展示
    val text = content?.trim()?.take(MAX_CONTENT_CHARS).orEmpty()
    text.takeIf { it.isEmpty() && imageUrls.isEmpty() }?.let { return null }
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
        liked = liked,
        imageUrls = imageUrls,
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

// 写路径纯函数：表单构造与响应映射单测直喂，不碰网络。

private const val FORM_CONTENT_TYPE = "application/x-www-form-urlencoded; charset=utf-8"
private const val MAX_POST_CHARS = 500
private const val MAX_IMAGE_BYTES = 10 * 1024 * 1024

private fun formBody(fields: List<Pair<String, String>>): String =
    fields.joinToString("&") { (k, v) -> "$k=${PlatformHttp.encode(v)}" }

/** 网易云发评论表单：threadId=R_SO_4_<歌曲id>（与读评论同一 thread 形态） */
internal fun neteasePostForm(songId: String, content: String): String = formBody(
    listOf("threadId" to "R_SO_4_$songId", "content" to content),
)

/** 网易云点赞表单：t=1 赞 t=0 取消 */
internal fun neteaseLikeForm(songId: String, commentId: String, like: Boolean): String =
    formBody(
        listOf(
            "threadId" to "R_SO_4_$songId",
            "commentId" to commentId,
            "t" to listOf("0", "1")[like.compareTo(false)],
        ),
    )

/** 网易云写响应：code=200 成功；301 登录过期；其余带服务端 msg/code 如实报 */
internal fun parseNeteaseWrite(root: JsonObject, action: String): CommentWriteResult =
    when (val code = root.int("code")) {
        200 -> CommentWriteResult.Success
        301 -> CommentWriteResult.Failure("网易云登录已过期，请重新登录后再$action")
        else -> CommentWriteResult.Failure(
            "网易云${action}被拒（code=$code" +
                root.str("msg")?.takeIf { it.isNotBlank() }
                    ?.let { " $it" }.orEmpty() + "）",
        )
    }

/** 哔哩已上传图片（upload_bfs 回的 url/宽高，img_size 单位 KB） */
internal data class BilibiliPicture(
    val url: String,
    val width: Int,
    val height: Int,
    val sizeKb: Double,
)

/** 哔哩发评论表单：oid=aid type=1，带图时 pictures 是 JSON 数组串 */
internal fun bilibiliPostForm(
    aid: String,
    content: String,
    csrf: String,
    picture: BilibiliPicture?,
): String = formBody(
    listOfNotNull(
        "oid" to aid,
        "type" to "1",
        "message" to content,
        picture?.let {
            "pictures" to "[{\"img_src\":\"${it.url}\",\"img_width\":${it.width}," +
                "\"img_height\":${it.height},\"img_size\":${it.sizeKb}}]"
        },
        "csrf" to csrf,
    ),
)

/** 哔哩点赞表单：action=1 赞 action=0 取消 */
internal fun bilibiliLikeForm(
    aid: String,
    commentId: String,
    like: Boolean,
    csrf: String,
): String = formBody(
    listOf(
        "oid" to aid,
        "type" to "1",
        "rpid" to commentId,
        "action" to listOf("0", "1")[like.compareTo(false)],
        "csrf" to csrf,
    ),
)

/** 哔哩写响应：code=0 成功；-101 未登录；-111 csrf 不符；其余带 message 如实报 */
internal fun parseBilibiliWrite(root: JsonObject, action: String): CommentWriteResult =
    when (val code = root.int("code")) {
        0 -> CommentWriteResult.Success
        -101 -> CommentWriteResult.Failure("哔哩登录已过期，请重新登录后再$action")
        -111 -> CommentWriteResult.Failure("哔哩 csrf 校验失败，请重新登录后再$action")
        else -> CommentWriteResult.Failure(
            "哔哩${action}被拒（code=$code" +
                root.str("message")?.takeIf { it.isNotBlank() }
                    ?.let { " $it" }.orEmpty() + "）",
        )
    }

/** 哔哩传图响应：code=0 且 data.image_url 非空才算传上，宽高缺失按 0 如实带 */
internal fun parseBilibiliUpload(root: JsonObject, byteSize: Int): BilibiliPicture? {
    val data = (root["data"] as? JsonObject)
        ?.takeIf { root.int("code") == 0 } ?: return null
    val url = data.str("image_url")?.takeIf { it.isNotBlank() } ?: return null
    return BilibiliPicture(
        url = url,
        width = data.int("image_width") ?: 0,
        height = data.int("image_height") ?: 0,
        sizeKb = data.str("img_size")?.toDoubleOrNull()
            ?: (byteSize / 1024.0),
    )
}

/** QQ g_tk 公开哈希：5381 起逐字 (hash<<5)+hash+code，取 31 位；无 key 回 5381 */
internal fun qqGtkHash(key: String?): Long =
    key?.takeIf { it.isNotBlank() }?.fold(5381L) { hash, ch ->
        hash + (hash shl 5) + ch.code
    }?.and(0x7fffffffL) ?: 5381L

/** QQ 发评论查询串：fcg_global_comment_h5 cmd=1（匿名探活回 code=1000 login check failed） */
internal fun qqPostQuery(
    numericId: String,
    uin: String,
    gtk: Long,
    content: String,
): String = formBody(
    listOf(
        "g_tk" to gtk.toString(),
        "loginUin" to uin,
        "hostUin" to "0",
        "format" to "json",
        "inCharset" to "utf8",
        "outCharset" to "utf-8",
        "cmd" to "1",
        "reqtype" to "2",
        "biztype" to "1",
        "topid" to numericId,
        "content" to content,
    ),
)

/** QQ 点赞查询串：fcg_global_comment_praise_h5 cmd=1 赞 cmd=2 取消 */
internal fun qqLikeQuery(
    commentId: String,
    uin: String,
    gtk: Long,
    like: Boolean,
): String = formBody(
    listOf(
        "g_tk" to gtk.toString(),
        "loginUin" to uin,
        "format" to "json",
        "inCharset" to "utf8",
        "outCharset" to "utf-8",
        "cmd" to listOf("2", "1")[like.compareTo(false)],
        "reqtype" to "2",
        "commentid" to commentId,
    ),
)

/** QQ 写响应：code=0 成功；1000 登录失效（匿名探活实证）；其余带 msg/code 如实报 */
internal fun parseQqWrite(root: JsonObject, action: String): CommentWriteResult =
    when (val code = root.int("code")) {
        0 -> CommentWriteResult.Success
        1000 -> CommentWriteResult.Failure("QQ音乐登录已过期，请重新登录后再$action")
        else -> CommentWriteResult.Failure(
            "QQ音乐${action}被拒（code=$code" +
                root.str("msg")?.takeIf { it.isNotBlank() }
                    ?.let { " $it" }.orEmpty() + "）",
        )
    }

/** 酷我点赞查询串：网页版 JS 抓包形态，digest=15 与读评论一致，prod=newWeb */
internal fun kuwoLikeQuery(
    sid: String,
    commentId: String,
    uid: String,
    like: Boolean,
): String = formBody(
    listOf(
        "f" to "web",
        "type" to listOf("cancel_like", "click_like")[like.compareTo(false)],
        "digest" to "15",
        "sid" to sid,
        "uid" to uid,
        "cid" to commentId,
        "prod" to "newWeb",
    ),
)

/** 酷我写响应：code="200" 成功；603 登录过期（匿名探活实证）；其余带 msg/code 如实报 */
internal fun parseKuwoWrite(root: JsonObject, action: String): CommentWriteResult =
    when (val code = root.str("code")) {
        "200" -> CommentWriteResult.Success
        "603" -> CommentWriteResult.Failure("酷我登录已过期，请重新登录后再$action")
        else -> CommentWriteResult.Failure(
            "酷我${action}被拒（code=$code" +
                root.str("msg")?.takeIf { it.isNotBlank() }
                    ?.let { " $it" }.orEmpty() + "）",
        )
    }

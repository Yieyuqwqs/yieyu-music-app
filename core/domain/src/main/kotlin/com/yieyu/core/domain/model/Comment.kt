package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform

/** 一条平台评论。[content] 是纯文本：各平台接口回的原文，UI 只用 Text 渲染，
 * 不解析 HTML / 链接 / 表情码，避免把平台内容当标记执行。[imageUrls] 是评论带的图片
 * （数据层已保证 https），[liked] 是当前登录账号是否已赞（匿名恒 false）。 */
data class SongComment(
    val id: String,
    val nickname: String,
    val avatarUrl: String?,
    val content: String,
    val timeMs: Long,
    val likeCount: Long,
    val isHot: Boolean = false,
    val liked: Boolean = false,
    val imageUrls: List<String> = emptyList(),
)

/** 发评论附带的一张图（用户选图后读入的字节，点发送才上传）。 */
class CommentImage(
    val bytes: ByteArray,
    val fileName: String,
    val mimeType: String,
)

/** 一页评论：热门与最新分开，因为各平台都是这样回的（网易云 hotComments/comments、
 * QQ hot_comment/comment、酷我 hot_comments/comments）。 */
data class CommentPage(
    val hot: List<SongComment> = emptyList(),
    val comments: List<SongComment> = emptyList(),
    val total: Long = 0L,
    val hasMore: Boolean = false,
    val note: String? = null,
) {
    val isEmpty: Boolean get() = hot.isEmpty() && comments.isEmpty()
}

/** 评论拉取结果：四种结局用类型区分，UI 穷尽 when 呈现，不靠「空列表 + 猜原因」。 */
sealed interface CommentResult {

    data class Page(val page: CommentPage) : CommentResult

    data class Empty(val total: Long = 0L) : CommentResult

    data class Unsupported(
        val platform: MusicPlatform,
        val reason: String,
    ) : CommentResult

    data class Failure(val message: String) : CommentResult
}

/** 发评论/点赞等写操作结果：成功、未登录（UI 引导去设置登录）、平台不支持、失败人话，
 * 四种结局分开，不假成功。 */
sealed interface CommentWriteResult {

    data object Success : CommentWriteResult

    data class NotLoggedIn(val platform: MusicPlatform) : CommentWriteResult

    data class Unsupported(
        val platform: MusicPlatform,
        val reason: String,
    ) : CommentWriteResult

    data class Failure(val message: String) : CommentWriteResult
}

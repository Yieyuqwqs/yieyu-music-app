package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform

/**
 * 一条平台评论（只读）。
 *
 * [content] 是**纯文本**：各平台接口回的原文，UI 只用 Text 渲染，
 * 不解析 HTML / 链接 / 表情码，避免把平台内容当标记执行。
 * [avatarUrl] 在数据层已归一为 https（非 https 的一律丢弃为 null）。
 * [timeMs] 统一毫秒（QQ/酷我/哔哩接口给的是秒，数据层已换算）。
 */
data class SongComment(
    val id: String,
    val nickname: String,
    val avatarUrl: String?,
    val content: String,
    val timeMs: Long,
    val likeCount: Long,
    val isHot: Boolean = false,
)

/**
 * 一页评论：热门与最新分开，因为各平台都是这样回的
 * （网易云 hotComments/comments、QQ hot_comment/comment、酷我 hot_comments/comments），
 * 热门只在第一页出现，后续页 [hot] 为空。
 *
 * [note] 是平台能力如实说明（如哔哩匿名接口只有热门、无最新分页），
 * 有就展示，没有就不编。
 */
data class CommentPage(
    val hot: List<SongComment> = emptyList(),
    val comments: List<SongComment> = emptyList(),
    val total: Long = 0L,
    val hasMore: Boolean = false,
    val note: String? = null,
) {
    val isEmpty: Boolean get() = hot.isEmpty() && comments.isEmpty()
}

/**
 * 评论拉取结果：四种结局用类型区分，UI 穷尽 when 呈现，
 * 不靠「空列表 + 猜原因」。
 *
 * - [Page]：有评论（可能只有热门、没有最新，如哔哩）
 * - [Empty]：接口通了、这首歌确实没有评论（或已翻到尾）
 * - [Unsupported]：该平台没有可用的匿名评论接口 / 缺评论资源 id，[reason] 如实说明
 * - [Failure]：网络/风控/接口异常，可重试
 */
sealed interface CommentResult {

    data class Page(val page: CommentPage) : CommentResult

    data class Empty(val total: Long = 0L) : CommentResult

    data class Unsupported(
        val platform: MusicPlatform,
        val reason: String,
    ) : CommentResult

    data class Failure(val message: String) : CommentResult
}

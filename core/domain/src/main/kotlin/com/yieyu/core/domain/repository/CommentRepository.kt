package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.CommentImage
import com.yieyu.core.domain.model.CommentResult
import com.yieyu.core.domain.model.CommentWriteResult
import com.yieyu.core.domain.model.Song

/** 能发文字评论的平台（形态均经匿名探活实证：网易云明文 api 回 301、哔哩 reply 回 -101、
 * QQ fcg_global_comment_h5 cmd=1 回 code=1000 login check failed）。
 * 酷我发评论 type 候选探活与乱写 type 同回 600、无实证，不给假入口。 */
val COMMENT_POST_PLATFORMS: Set<MusicPlatform> = setOf(
    MusicPlatform.NETEASE,
    MusicPlatform.QQ,
    MusicPlatform.BILIBILI,
)

/** 能给评论点赞的平台（QQ praise 接口匿名回 1000、酷我网页版 JS 抓包 click_like/cancel_like
 * 且匿名探活回 603 登录过期，与乱写 type 的 600 不同，形态成立）。 */
val COMMENT_LIKE_PLATFORMS: Set<MusicPlatform> = setOf(
    MusicPlatform.NETEASE,
    MusicPlatform.QQ,
    MusicPlatform.KUWO,
    MusicPlatform.BILIBILI,
)

/** 能带图发评论的平台：哔哩先传图（upload_bfs）再带 pictures 发；
 * 网易云歌曲评论带图形态查无实证（公开资料只有头像/封面/动态传图），不假装。 */
val COMMENT_IMAGE_PLATFORMS: Set<MusicPlatform> = setOf(MusicPlatform.BILIBILI)

/** 歌曲评论。分页在域层统一成 [page]（0 起）+ [pageSize]：
 * 各平台的 offset/pagenum/start/pn 差异是数据层的事，UI 只管「下一页」。
 * 写操作（发评论/点赞）必须已登录该平台，只在用户主动点击时触发。 */
interface CommentRepository {

    suspend fun comments(song: Song, page: Int, pageSize: Int = 20): CommentResult

    /** 发一条评论（可带一张图，平台不支持带图时如实 Unsupported）。 */
    suspend fun postComment(
        song: Song,
        text: String,
        image: CommentImage? = null,
    ): CommentWriteResult

    /** 给评论点赞/取消赞（[like] true=赞 false=取消）。 */
    suspend fun likeComment(
        song: Song,
        commentId: String,
        like: Boolean,
    ): CommentWriteResult
}

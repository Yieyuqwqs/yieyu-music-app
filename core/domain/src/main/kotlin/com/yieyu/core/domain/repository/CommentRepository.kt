package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.CommentResult
import com.yieyu.core.domain.model.Song

/** 歌曲评论（只读）。分页在域层统一成 [page]（0 起）+ [pageSize]：
 * 各平台的 offset/pagenum/start/pn 差异是数据层的事，UI 只管「下一页」。 */
interface CommentRepository {

    suspend fun comments(song: Song, page: Int, pageSize: Int = 20): CommentResult
}

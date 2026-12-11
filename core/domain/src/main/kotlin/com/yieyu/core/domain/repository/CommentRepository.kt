package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.CommentResult
import com.yieyu.core.domain.model.Song

/**
 * 歌曲评论（只读）。
 *
 * 分页在域层统一成 [page]（0 起）+ [pageSize]：各平台的 offset/pagenum/start/pn
 * 差异是数据层的事，UI 只管「下一页」。热门评论只在第 0 页返回。
 *
 * 接入程度以匿名公开接口实测为准（2026-12-11）：
 * 网易云 / QQ / 酷我 / 哔哩（仅热门）可读；酷狗评论接口匿名被拒、
 * 其余平台无公开接口，一律回 [CommentResult.Unsupported]，不造假数据。
 * 发表评论不在范围内（需平台账号与写接口），UI 明示只读。
 */
interface CommentRepository {

    suspend fun comments(song: Song, page: Int, pageSize: Int = 20): CommentResult
}

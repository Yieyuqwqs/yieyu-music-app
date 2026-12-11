package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPart

/**
 * 歌曲分段（哔哩多P视频的分P列表）。
 *
 * 只有哔哩歌曲有分P；其它平台返回空列表，UI 据此不给入口（不做假功能）。
 * 网络失败抛带可读 message 的异常，由 UI 如实呈现，不返回假空列表冒充单P。
 */
interface SongPartsRepository {

    /** [song] 的全部分P（P1 在首位）；单P视频返回只有一项的列表 */
    suspend fun parts(song: Song): List<SongPart>
}

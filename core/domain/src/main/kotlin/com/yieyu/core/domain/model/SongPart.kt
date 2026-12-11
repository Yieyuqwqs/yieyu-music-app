package com.yieyu.core.domain.model

/**
 * 一首歌的一个分段（目前只有哔哩多P视频有这个概念）。
 *
 * [song] 是这一P对应的可播歌曲变体：id 形态 `BVxxx#页码`（P1 不带后缀，
 * 与搜索/收藏夹导入的老数据一致），标题是分P名、时长是这一P的时长。
 * 队列/收藏/下载/解析都按普通 [Song] 走，不需要为分P另开一条链路。
 */
data class SongPart(
    /** 第几P，1 起 */
    val page: Int,
    val title: String,
    val durationMs: Long,
    val song: Song,
)

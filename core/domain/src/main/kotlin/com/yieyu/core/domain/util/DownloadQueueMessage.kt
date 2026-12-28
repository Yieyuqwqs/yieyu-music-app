package com.yieyu.core.domain.util

/** 下载入队结果文案的唯一出处：专辑/歌手/歌单/在线歌单四个 ViewModel
 * 共用，added = 0 表示已在队列（去重命中），文案逐字沿用原各页写法。 */
object DownloadQueueMessage {

    /** 单曲入队：报音质档位 */
    fun single(added: Int, qualityLabel: String): String =
        "这首已经在下载队列里了".takeIf { added == 0 } ?: "已加入下载队列（$qualityLabel）"

    /** 批量入队：报实际新增首数 */
    fun batch(added: Int): String =
        "这些歌已经在下载队列里了".takeIf { added == 0 } ?: "已加入下载队列 $added 首"
}

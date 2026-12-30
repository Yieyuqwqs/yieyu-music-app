package com.yieyu.core.player.playback

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.isLocalFile

/** 列表可见时的投机预解析策略（纯逻辑）：搜索结果一出来，用户大概率点前几首——提前把前 1~2 首的直链解析进
 * UrlResolver 缓存，点击时 setQueue 的首曲解析直接命中缓存。 */
object PrefetchPolicy {

    /** 本次允许投机预解析的上限（见类注释的节流口径） */
    @Suppress("UNUSED_PARAMETER")
    fun candidateLimit(meteredNetwork: Boolean, dataSaverEnabled: Boolean): Int = 0

    /** 从可见列表里挑出要预解析的歌：过滤本地、去重、按原序取上限内 */
    fun selectCandidates(
        songs: List<Song>,
        meteredNetwork: Boolean,
        dataSaverEnabled: Boolean,
    ): List<Song> {
        val limit = candidateLimit(meteredNetwork, dataSaverEnabled)
        return songs
            .filterNot { it.isLocalFile() }
            .distinctBy { "${it.source.name}|${it.id}" }
            .take(limit.coerceAtLeast(0))
    }
}

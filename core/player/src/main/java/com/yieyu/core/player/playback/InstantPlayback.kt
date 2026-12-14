package com.yieyu.core.player.playback

import androidx.media3.exoplayer.DefaultLoadControl
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.isLocalFile

/** 按 [PlaybackBufferPolicy] 构建 LoadControl（三处播放器共用，参数只此一份） */
fun instantLoadControl(): DefaultLoadControl = DefaultLoadControl.Builder()
    .setBufferDurationsMs(
        PlaybackBufferPolicy.MIN_BUFFER_MS,
        PlaybackBufferPolicy.MAX_BUFFER_MS,
        PlaybackBufferPolicy.BUFFER_FOR_PLAYBACK_MS,
        PlaybackBufferPolicy.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
    )
    .setBackBuffer(PlaybackBufferPolicy.BACK_BUFFER_MS, false)
    .setPrioritizeTimeOverSizeThresholds(true)
    .build()

/** 秒播缓冲策略（纯逻辑，ExoMusicPlayer / DualEar / Dj 三处播放器共用同一组数）。 */
object PlaybackBufferPolicy {
    const val MIN_BUFFER_MS = 15_000
    const val MAX_BUFFER_MS = 45_000
    const val BUFFER_FOR_PLAYBACK_MS = 800
    const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 2_500
    const val BACK_BUFFER_MS = 10_000
}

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
        if (limit <= 0) return emptyList()
        return songs
            .filterNot { it.isLocalFile() }
            .distinctBy { "${it.source.name}|${it.id}" }
            .take(limit)
    }
}

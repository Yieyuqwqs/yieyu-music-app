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

/**
 * 秒播缓冲策略（纯逻辑，ExoMusicPlayer / DualEar / Dj 三处播放器共用同一组数）。
 *
 * 背景：此前没设 LoadControl，吃 Media3 默认值
 * （minBuffer=50s、maxBuffer=50s、bufferForPlayback=2.5s、rebuffer=5s）。
 * 那组数是给视频的：点歌后直链已到手，ExoPlayer 还要先攒满 2.5 秒
 * **媒体时长**才出声——网速远超码率时这段攒数也要等好几百毫秒，
 * 网速接近码率时就是实打实的 2.5 秒静默。音频不需要这么保守。
 *
 * 取值论证（bufferForPlaybackMs=800）：
 * - 800ms 媒体时长 ≈ 320kbps 时 32KB、FLAC 16/44.1（约 0.9Mbps）90KB、
 *   FLAC 24/96（约 4.6Mbps）460KB。正常宽带/4G 下这点数据一个
 *   RTT + 慢启动窗口就到，攒数不再是起播瓶颈，瓶颈回到解析与建连。
 * - 再往下压（如 200ms）收益递减且风险陡增：解码器初始化、首帧
 *   extractor 嗅探、AudioTrack 预填都要吃掉一部分，攒太少容易
 *   「出声半秒又缓冲」，听感比晚 300ms 出声更差。
 * - 持续带宽低于码率时任何阈值都救不了，只能靠 rebuffer 阈值
 *   （2.5s）攒一口大的再播，避免反复卡顿；它比首播阈值大，
 *   是因为用户已经在听了，宁可多等一次、少断几次。
 * - minBuffer=15s：起播后加载器至少攒到 15 秒才歇，短暂抖动
 *   （切基站、进电梯）不立刻断声；maxBuffer=45s 封顶预下载量，
 *   用户切歌时浪费的流量至多约 45 秒音频（320kbps≈1.8MB、
 *   24/96≈26MB 是极端值，实际受 targetBufferBytes 与网速双限），
 *   比默认 50s 略收，且内存里常驻的已缓冲数据同比例封顶。
 * - prioritizeTimeOverSizeThresholds=true：按时长判「攒够了」，
 *   不让默认字节目标在高码率时提前停载、低码率时无限多载。
 * - backBuffer=10s：往回 seek 10 秒内不重新拉流，秒回；代价是
 *   多常驻至多 10 秒已播数据，音频量级可接受。
 *
 * 不变量（单测守）：0 < playback <= rebuffer <= min <= max，
 * 且 playback 在 500..1000 的秒播量级内——以后谁调参调出
 * 「又要攒几秒才出声」，单测先红。
 */
object PlaybackBufferPolicy {
    const val MIN_BUFFER_MS = 15_000
    const val MAX_BUFFER_MS = 45_000
    const val BUFFER_FOR_PLAYBACK_MS = 800
    const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 2_500
    const val BACK_BUFFER_MS = 10_000
}

/**
 * 列表可见时的投机预解析策略（纯逻辑）：搜索结果一出来，
 * 用户大概率点前几首——提前把前 1~2 首的直链解析进 UrlResolver
 * 缓存，点击时 setQueue 的首曲解析直接命中缓存，省掉整段
 * 解析往返（成功路径通常 0.3~1.3s，是点歌延迟的大头）。
 *
 * 节流口径（预解析是投机行为，不能拿用户流量和解析服务开玩笑）：
 * - 只预解析排在最前的候选：非计费网络 2 首、计费网络 1 首、
 *   计费网络 + 省流量模式开着则 0 首（用户已明确表态省流量，
 *   投机请求一律不发；真点了歌该解析照常解析）。
 * - 本地文件不预解析：本地直通零延迟，预解析纯属浪费。
 * - 同一首歌（source+id）去重；已在缓存里的由调用方 peek 过滤，
 *   这里不感知缓存，保持纯函数。
 * - 预解析只取直链（几百字节 JSON），不预下载音频本体：
 *   流量成本可忽略，压力主要在解析通道，所以上限压在 2。
 */
object PrefetchPolicy {

    /** 本次允许投机预解析的上限（见类注释的节流口径） */
    fun candidateLimit(meteredNetwork: Boolean, dataSaverEnabled: Boolean): Int = when {
        meteredNetwork && dataSaverEnabled -> 0
        meteredNetwork -> 1
        else -> 2
    }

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

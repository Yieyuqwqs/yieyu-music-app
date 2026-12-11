package com.yieyu.core.domain.codec

import com.yieyu.core.domain.model.Song

/**
 * 进程死亡后冷启动恢复的纯逻辑（不依赖 Android API，便于单测）。
 *
 * 恢复的原则：**宁可降级也不能崩、不能惊吓用户**。
 * - 快照里的下标可能已经对不上（老版本记录被丢弃、队列被写脏），
 *   用当前曲的键（source|id）重新定位，定位不到才退回钳制后的下标；
 * - 进度被写脏（负数/天文数字/超过曲长）一律钳进合理范围，
 *   且不落在曲尾整点上——暂停态 prepare 在整点会直接切到下一首，
 *   用户看到的当前曲就莫名换了；
 * - 自动出声需要两个条件同时成立：用户开了「启动后自动播放」，
 *   且进程被杀时确实在播（或有播放意图）。用户明明暂停了再杀进程，
 *   冷启动不该自作主张响起来。
 */
object PlaybackRestore {

    /** 进度上限：时长未知时也不接受超过一天的进度（写脏数据） */
    const val MAX_POSITION_MS: Long = 24L * 60L * 60L * 1000L

    /** 曲尾留白：恢复进度离曲尾至少留这么多，避免 prepare 即切歌 */
    const val END_GUARD_MS: Long = 1_000L

    /** 当前曲的稳定键，与播放器内部 keyOf 同口径：source.name|id */
    fun keyOf(song: Song): String = "${song.source.name}|${song.id}"

    /**
     * 在解码后的队列里定位当前曲。
     *
     * [storedIndex] 处正好是 [currentKey] 就用它（同曲在队列里出现多次时
     * 保住用户当时那一份）；否则取离 [storedIndex] 最近的一份匹配；
     * 没有键或键对不上（老快照/写脏）退回钳制后的下标。
     * 队列为空返回 -1，调用方据此放弃恢复。
     */
    fun resolveIndex(queue: List<Song>, storedIndex: Int, currentKey: String?): Int {
        if (queue.isEmpty()) return -1
        val clamped = storedIndex.coerceIn(0, queue.lastIndex)
        if (currentKey.isNullOrBlank()) return clamped
        if (keyOf(queue[clamped]) == currentKey) return clamped
        var best = -1
        var bestDistance = Int.MAX_VALUE
        queue.forEachIndexed { index, song ->
            if (keyOf(song) == currentKey) {
                val distance = kotlin.math.abs(index - clamped)
                if (distance < bestDistance) {
                    best = index
                    bestDistance = distance
                }
            }
        }
        return if (best >= 0) best else clamped
    }

    /**
     * 钳制恢复进度：负数归零；时长已知时不超过「曲长 - 曲尾留白」
     * （短曲/时长小于留白时归零从头播，不给负数）；时长未知时
     * 只钳到 [MAX_POSITION_MS]，真实时长拿到后播放器自己会处理越界。
     */
    fun sanitizePosition(positionMs: Long, durationMs: Long): Long {
        val nonNegative = positionMs.coerceAtLeast(0L)
        return if (durationMs > 0L) {
            nonNegative.coerceAtMost((durationMs - END_GUARD_MS).coerceAtLeast(0L))
        } else {
            nonNegative.coerceAtMost(MAX_POSITION_MS)
        }
    }

    /** 冷启动是否自动出声：设置开了 **且** 被杀时在播，缺一不可 */
    fun shouldAutoPlay(autoPlayOnStart: Boolean, wasPlaying: Boolean): Boolean =
        autoPlayOnStart && wasPlaying
}

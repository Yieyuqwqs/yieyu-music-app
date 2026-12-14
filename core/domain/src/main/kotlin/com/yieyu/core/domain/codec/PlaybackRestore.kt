package com.yieyu.core.domain.codec

import com.yieyu.core.domain.model.Song

/** 进程死亡后冷启动恢复的纯逻辑（不依赖 Android API，便于单测）。恢复的原则：宁可降级也不能崩、
 * 不能惊吓用户。 */
object PlaybackRestore {

    /** 进度上限：时长未知时也不接受超过一天的进度（写脏数据） */
    const val MAX_POSITION_MS: Long = 24L * 60L * 60L * 1000L

    /** 曲尾留白：恢复进度离曲尾至少留这么多，避免 prepare 即切歌 */
    const val END_GUARD_MS: Long = 1_000L

    /** 当前曲的稳定键，与播放器内部 keyOf 同口径：source.name|id */
    fun keyOf(song: Song): String = "${song.source.name}|${song.id}"

    /** 在解码后的队列里定位当前曲。 */
    fun resolveIndex(queue: List<Song>, storedIndex: Int, currentKey: String?): Int {
        val clamped = storedIndex.coerceIn(0, queue.lastIndex.coerceAtLeast(0))
        // 同键多首取离存档下标最近的一首（并列取先出现者，与逐个扫描同口径）；
        // 空队列/无键/键对不上都落回 clamped，空队列再由 takeIf 落 -1
        return queue.indices
            .filter { keyOf(queue[it]) == currentKey }
            .minByOrNull { kotlin.math.abs(it - clamped) }
            ?.takeIf { !currentKey.isNullOrBlank() }
            ?: clamped.takeIf { queue.isNotEmpty() } ?: -1
    }

    /** 钳制恢复进度：负数归零；时长已知时不超过「曲长 - 曲尾留白」（短曲/时长小于留白时归零从头播，不给负数）；
     * 时长未知时只钳到 [MAX_POSITION_MS]，真实时长拿到后播放器自己会处理越界。 */
    fun sanitizePosition(positionMs: Long, durationMs: Long): Long {
        val nonNegative = positionMs.coerceAtLeast(0L)
        return if (durationMs > 0L) {
            nonNegative.coerceAtMost((durationMs - END_GUARD_MS).coerceAtLeast(0L))
        } else {
            nonNegative.coerceAtMost(MAX_POSITION_MS)
        }
    }

    /** 冷启动是否自动出声：只认设置开关，开了就播 */
    fun shouldAutoPlay(autoPlayOnStart: Boolean): Boolean = autoPlayOnStart
}

package com.yieyu.core.domain.util

/**
 * 倒放的纯逻辑：进度映射与资格判定。
 *
 * 实现形态（core:player 的 ReverseRenderer）：把本地/已下载文件整首
 * 解码成 PCM、帧序翻转写成反转 WAV，再当普通本地文件播。
 * 不做「边播边倒」——压缩流没有随机帧访问，硬做只能整首进内存，
 * 长文件必爆；落盘渲染内存恒定，代价是开播前等几秒（界面报进度）。
 *
 * 进度语义：反转文件的位置 p 对应原曲位置 duration - p。
 * 进度条仍从左往右走（播的是反转时间线），界面另行标注原曲位置，
 * 拖动进度条 seek 的是反转时间线——与听到的内容一致，不拧巴。
 */
object ReversePlaybackLogic {

    /** 原曲位置 → 反转文件位置（切入倒放时保内容点） */
    fun toReversedPositionMs(originalPositionMs: Long, durationMs: Long): Long {
        if (durationMs <= 0L) return 0L
        return (durationMs - originalPositionMs.coerceIn(0L, durationMs))
            .coerceIn(0L, durationMs)
    }

    /** 反转文件位置 → 原曲位置（退出倒放 / 界面标注用），与上式互逆 */
    fun toOriginalPositionMs(reversedPositionMs: Long, durationMs: Long): Long =
        toReversedPositionMs(reversedPositionMs, durationMs)

    /**
     * 渲染缓存键：源 Uri + 文件大小（大小读不到用时长兜底）。
     * 同一文件改了内容但大小不变会命中旧缓存——本地音乐文件极少原地改写，
     * 接受这个取舍换简单；缓存目录有容量上限自动淘汰。
     */
    fun cacheKey(sourceUri: String, sizeBytes: Long, durationMs: Long): String {
        val identity = "$sourceUri|$sizeBytes|$durationMs"
        // FNV-1a 64 位：纯逻辑无平台依赖，碰撞概率对缓存键足够低
        var hash = -3750763034362895579L // 0xcbf29ce484222325
        for (byte in identity.encodeToByteArray()) {
            hash = hash xor (byte.toLong() and 0xFF)
            hash *= 1099511628211L // 0x100000001b3
        }
        return "rev_" + hash.toULong().toString(16).padStart(16, '0')
    }

    /** 反转版标题：后缀标注，列表/通知栏一眼能看出在倒放 */
    fun reversedTitle(originalTitle: String): String = "$originalTitle（倒放）"

    fun isReversedTitle(title: String): Boolean = title.endsWith("（倒放）")
}

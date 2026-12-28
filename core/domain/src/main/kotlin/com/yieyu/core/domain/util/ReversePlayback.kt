package com.yieyu.core.domain.util

/** 倒放的纯逻辑：进度映射与资格判定。实现形态（core:player 的 ReverseRenderer）：
 * 把本地/已下载文件整首解码成 PCM、帧序翻转写成反转 WAV，再当普通本地文件播。 */
object ReversePlaybackLogic {

    /** 原曲位置 → 反转文件位置（切入倒放时保内容点） */
    fun toReversedPositionMs(originalPositionMs: Long, durationMs: Long): Long {
        val safeDuration = durationMs.coerceAtLeast(0L)
        return (safeDuration - originalPositionMs.coerceIn(0L, safeDuration))
            .coerceIn(0L, safeDuration)
    }

    /** 反转文件位置 → 原曲位置（退出倒放 / 界面标注用），与上式互逆 */
    fun toOriginalPositionMs(reversedPositionMs: Long, durationMs: Long): Long =
        toReversedPositionMs(reversedPositionMs, durationMs)

    /** 渲染缓存键：源 Uri + 文件大小（大小读不到用时长兜底）。同一文件改了内容但大小不变会命中旧缓存——本地
     * 音乐文件极少原地改写，接受这个取舍换简单；缓存目录有容量上限自动淘汰。 */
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

package com.yieyu.core.ui

/**
 * 时间格式化的唯一实现。
 *
 * 原本 `feature:player` 与 `feature:search` 各有一份一模一样的私有函数，
 * 两处都改才一致——这类重复最典型的后果就是"播放页显示 1:05、列表显示 01:05"。
 */
fun formatDuration(durationMs: Long): String {
    val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return minutes.toString() + ":" + seconds.toString().padStart(2, '0')
}

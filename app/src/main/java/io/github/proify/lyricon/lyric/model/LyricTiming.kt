/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.lyric.model

import io.github.proify.lyricon.lyric.model.interfaces.ILyricTiming
import kotlinx.serialization.Serializable

/** 歌词时间信息，纯生命周期数据类。实现 [ILyricTiming] 的三元组（开始/结束/持续时间），
 * 不含文本等内容字段。 */
@Serializable
data class LyricTiming(
    override var begin: Long,
    override var end: Long,
    override var duration: Long
) : ILyricTiming

/** 构造期的持续时间兜底。仅在 `duration == 0` 且 `end > begin` 时用 `end
 * - begin` 补全，其余情况原样返回；[LyricTiming] 刻意不参与兜底。 */
internal fun fillZeroDuration(begin: Long, end: Long, duration: Long): Long =
    if (duration == 0L && end > begin) end - begin else duration

/** 规范化期的持续时间兜底。`duration > 0` 时原样保留；否则以 `end - begin` 为准，
 * 用于修正歌词源里"duration 缺失或为负"的脏数据。 */
internal fun resolveDuration(begin: Long, end: Long, duration: Long): Long =
    if (duration > 0L) duration else end - begin

/** 时间轴是否有效。有效时间轴满足 `begin >= 0` 且 `end > begin`，
 * 与 [ILyricTiming] 的契约一致。@return 时间轴是否有效； */
internal fun ILyricTiming.hasValidTiming(): Boolean = begin >= 0 && end > begin

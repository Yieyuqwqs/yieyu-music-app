package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.Lyric

/**
 * 歌词校准（纯逻辑，可单测）：整体偏移 + 逐行偏移，单位 ms。
 *
 * 语义：正数 = 歌词整体/该行**推迟**出现（原歌词抢拍时往后拖），
 * 负数 = 提前。逐行偏移以行下标为键，并记 [lineCount] 做指纹：
 * 同一首歌换了歌词源、行数变了，旧的逐行偏移对不上行就整组作废
 * （只保留整体偏移），宁可不校也不把偏移套到错的行上。
 */
data class LyricCalibration(
    val globalOffsetMs: Long = 0L,
    val lineOffsetsMs: Map<Int, Long> = emptyMap(),
    /** 逐行偏移对应的歌词行数指纹；0 = 没有逐行偏移 */
    val lineCount: Int = 0,
) {
    val isIdentity: Boolean
        get() = globalOffsetMs == 0L && lineOffsetsMs.isEmpty()

    fun normalized(): LyricCalibration = copy(
        globalOffsetMs = globalOffsetMs.coerceIn(-MAX_OFFSET_MS, MAX_OFFSET_MS),
        lineOffsetsMs = lineOffsetsMs
            .filterKeys { it >= 0 }
            .mapValues { (_, v) -> v.coerceIn(-MAX_OFFSET_MS, MAX_OFFSET_MS) }
            .filterValues { it != 0L },
    )

    /** 第 [index] 行的总偏移（整体 + 逐行；指纹对不上时逐行不算） */
    fun offsetFor(index: Int, totalLines: Int): Long =
        globalOffsetMs + if (lineCount == totalLines) {
            lineOffsetsMs[index] ?: 0L
        } else {
            0L
        }

    /**
     * 把校准套到一份原始歌词上，返回新歌词（原歌词不动，校准工具
     * 还要拿原始时间显示）。行与逐字用同一偏移，逐字相对行的时间不变；
     * 时间钳到 >= 0 并保持行序单调不减，`lineAt` 的二分/顺序假设不破。
     */
    fun applyTo(lyric: Lyric): Lyric {
        if (isIdentity || lyric.lines.isEmpty()) return lyric
        var previousMs = 0L
        val lines = lyric.lines.mapIndexed { index, line ->
            val delta = offsetFor(index, lyric.lines.size)
            if (delta == 0L && line.timeMs >= previousMs) {
                previousMs = line.timeMs
                line
            } else {
                val shifted = (line.timeMs + delta).coerceAtLeast(previousMs)
                previousMs = shifted
                // 实际生效的位移（被 0/单调钳过后可能小于 delta），
                // 逐字跟实际位移走，不跟名义 delta 走，避免字跑到行外
                val applied = shifted - line.timeMs
                line.copy(
                    timeMs = shifted,
                    words = if (applied == 0L) {
                        line.words
                    } else {
                        line.words.map { word ->
                            word.copy(
                                startMs = (word.startMs + applied).coerceAtLeast(0L),
                            )
                        }
                    },
                )
            }
        }
        return lyric.copy(lines = lines)
    }

    /**
     * 播放页快速微调：整体偏移步进 [deltaMs]（正 = 推迟，负 = 提前），
     * 钳在 ±[MAX_OFFSET_MS]；逐行偏移原样保留。重置走
     * `copy(globalOffsetMs = 0)`（只归零整体，不动逐行校准）。
     */
    fun steppedGlobalOffset(deltaMs: Long): LyricCalibration = copy(
        globalOffsetMs = (globalOffsetMs + deltaMs)
            .coerceIn(-MAX_OFFSET_MS, MAX_OFFSET_MS),
    )

    /** 设某一行的逐行偏移（0 = 清除该行）；[totalLines] 更新指纹 */
    fun withLineOffset(index: Int, offsetMs: Long, totalLines: Int): LyricCalibration {
        val next = lineOffsetsMs.toMutableMap()
        if (offsetMs == 0L) next.remove(index) else next[index] = offsetMs
        return copy(
            lineOffsetsMs = next,
            lineCount = if (next.isEmpty()) 0 else totalLines,
        ).normalized()
    }

    /** 紧凑落盘编码：`global;lineCount;idx:offset,idx:offset` */
    fun encode(): String {
        val lines = lineOffsetsMs.entries
            .sortedBy { it.key }
            .joinToString(",") { "${it.key}:${it.value}" }
        return "$globalOffsetMs;$lineCount;$lines"
    }

    companion object {
        const val MAX_OFFSET_MS = 10_000L

        /** 逐行拖动时与相邻行至少留的间隔，避免两行叠成同一时刻 */
        const val MIN_LINE_GAP_MS = 50L

        fun decode(raw: String?): LyricCalibration {
            if (raw.isNullOrBlank()) return LyricCalibration()
            val parts = raw.split(';')
            if (parts.size < 2) return LyricCalibration()
            val global = parts[0].toLongOrNull() ?: return LyricCalibration()
            val count = parts[1].toIntOrNull() ?: 0
            val offsets = parts.getOrNull(2).orEmpty()
                .split(',')
                .mapNotNull { entry ->
                    val kv = entry.split(':')
                    if (kv.size != 2) return@mapNotNull null
                    val index = kv[0].toIntOrNull() ?: return@mapNotNull null
                    val value = kv[1].toLongOrNull() ?: return@mapNotNull null
                    index to value
                }
                .toMap()
            return LyricCalibration(
                globalOffsetMs = global,
                lineOffsetsMs = offsets,
                lineCount = if (offsets.isEmpty()) 0 else count,
            ).normalized()
        }

        /**
         * 逐行偏移的可拖范围：拖完后该行仍夹在相邻行之间（留
         * [MIN_LINE_GAP_MS]），且不早于 0。整体偏移对相邻行同样生效、
         * 在相对位置上抵消，只影响 0 下限，所以要传进来。
         */
        fun clampLineOffset(
            lyric: Lyric,
            index: Int,
            desiredMs: Long,
            globalOffsetMs: Long = 0L,
        ): Long {
            val line = lyric.lines.getOrNull(index) ?: return 0L
            val prev = lyric.lines.getOrNull(index - 1)
            val next = lyric.lines.getOrNull(index + 1)
            val low = maxOf(
                -line.timeMs - globalOffsetMs,
                if (prev != null) prev.timeMs + MIN_LINE_GAP_MS - line.timeMs else Long.MIN_VALUE / 4,
                -MAX_OFFSET_MS,
            )
            val high = minOf(
                if (next != null) next.timeMs - MIN_LINE_GAP_MS - line.timeMs else MAX_OFFSET_MS,
                MAX_OFFSET_MS,
            )
            // 相邻行本身挤得比间隔还近时 low>high：退回夹在原地附近，不硬拖
            if (low > high) return desiredMs.coerceIn(high, low).coerceIn(-MAX_OFFSET_MS, MAX_OFFSET_MS)
            return desiredMs.coerceIn(low, high)
        }
    }
}

package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.LyricLine

/**
 * 歌词视频的片段规划（纯逻辑，编码在 feature 层用 MediaCodec 执行）。
 *
 * 用户选起始行 + 时长档位，这里算出实际片段：起止时间、帧数、
 * 每帧该显示哪一行。时长钳制到歌词/歌曲真实范围——选了 60 秒但
 * 歌只剩 20 秒就如实只做 20 秒，UI 显示实际时长，不假装。
 *
 * 视频无声：本机没有这首歌的音频文件可混流（在线直链不落盘），
 * 只有封面 + 歌词滚动画面，UI 必须写明，不冒充带声音的 MV。
 */
data class LyricVideoSegment(
    /** 片段在歌曲中的起始位置（毫秒，= 起始行时间） */
    val startMs: Long,
    /** 片段实际时长（毫秒，已钳制） */
    val durationMs: Long,
    /** 片段内涉及的行（时间已换算为相对片段起点的偏移） */
    val lines: List<LyricLine>,
    val fps: Int = LyricVideoPlan.FPS,
) {
    val frameCount: Int
        get() = ((durationMs * fps) / 1000L).toInt().coerceAtLeast(1)

    /** 第 [frame] 帧的呈现时间（微秒，MediaCodec PTS 口径） */
    fun framePtsUs(frame: Int): Long = frame * 1_000_000L / fps

    /** 片段内偏移 [offsetMs] 处当前行下标；还没到第一行时为 -1（前奏画面） */
    fun activeLineIndexAt(offsetMs: Long): Int =
        lines.indexOfLast { it.timeMs <= offsetMs }

    /** 片段进度 0..1（画面进度条用） */
    fun progressAt(offsetMs: Long): Float =
        if (durationMs <= 0L) 1f else (offsetMs.toFloat() / durationMs).coerceIn(0f, 1f)
}

object LyricVideoPlan {

    const val FPS = 24

    /** 时长档位（秒）；最后一档 0 = 到歌词结束（仍受上限钳制） */
    val DURATION_OPTIONS_SEC = listOf(15, 30, 60, 0)

    /** 片段时长上限：再长编码时间和文件体积都不划算，分享场景也用不上 */
    const val MAX_DURATION_MS = 90_000L

    /** 片段最短时长：短于这个不值得生成，UI 直接禁用 */
    const val MIN_DURATION_MS = 3_000L

    /**
     * 规划片段。[startLineIndex] 起始行，[durationSec] 档位（0=到结尾），
     * [songDurationMs] 歌曲总时长（0=未知，只按歌词末行钳制）。
     * 规划不出来（无歌词/起始行越界/剩余太短）返回 null，UI 如实禁用并说明。
     */
    fun plan(
        lines: List<LyricLine>,
        startLineIndex: Int,
        durationSec: Int,
        songDurationMs: Long,
    ): LyricVideoSegment? {
        if (lines.isEmpty() || startLineIndex !in lines.indices) return null
        val sorted = lines.sortedBy { it.timeMs }
        val startMs = sorted[startLineIndex].timeMs.coerceAtLeast(0L)

        // 内容终点：歌词末行再留 4 秒收尾；歌曲总时长已知时取更小者
        val lyricEndMs = sorted.last().timeMs + TAIL_MS
        val contentEndMs = if (songDurationMs > 0L) {
            minOf(lyricEndMs, songDurationMs)
        } else {
            lyricEndMs
        }
        val wantedMs = if (durationSec <= 0) {
            MAX_DURATION_MS
        } else {
            durationSec * 1000L
        }
        val durationMs = minOf(wantedMs, MAX_DURATION_MS, contentEndMs - startMs)
        if (durationMs < MIN_DURATION_MS) return null

        val endMs = startMs + durationMs
        val segmentLines = sorted
            .filter { it.timeMs in startMs until endMs }
            .map { it.copy(timeMs = it.timeMs - startMs) }
        if (segmentLines.isEmpty()) return null
        return LyricVideoSegment(
            startMs = startMs,
            durationMs = durationMs,
            lines = segmentLines,
        )
    }

    private const val TAIL_MS = 4_000L
}

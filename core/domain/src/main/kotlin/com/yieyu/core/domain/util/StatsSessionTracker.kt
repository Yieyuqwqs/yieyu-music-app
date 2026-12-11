package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.ListeningStatsLogic
import com.yieyu.core.domain.model.Song

/**
 * 把播放状态流折算成「一段收听」的纯状态机。
 *
 * 为什么单独抽出来：统计记录点要接现有播放状态变化，但绝不能每 tick 写盘。
 * 这里只做内存累计，产出 [Flush] 事件的时机只有三种：
 * 1. 有效播放门槛刚被跨过（次数立刻落盘，进程被杀也不丢这次计数）；
 * 2. 累计未结算时长达到 [CHECKPOINT_MS]（长听一首歌时定期落盘）；
 * 3. 切歌 / 暂停 / 播完 / 停止（结算尾巴）。
 *
 * 收听时长按墙钟 × 倍速折算（2 倍速听 30 秒墙钟 = 听了 60 秒内容），
 * 单个 tick 的增量有上限，系统休眠/进程冻结回来不会把一夜算成听歌时长。
 */
class StatsSessionTracker {

    /** 一次需要落盘的结算 */
    data class Flush(
        val song: Song,
        val listenedDeltaMs: Long,
        /** 这段里是否包含一次刚跨过门槛的有效播放 */
        val effectivePlay: Boolean,
    )

    private var song: Song? = null
    private var durationMs: Long = 0L
    private var lastTickMs: Long? = null
    private var lastPositionMs: Long = 0L

    /** 本次连续收听已听的媒体时长（含已结算部分，判定门槛用） */
    private var sessionListenedMs: Long = 0L

    /** 已累计但还没产出 Flush 的部分 */
    private var pendingMs: Long = 0L
    private var effectiveCounted: Boolean = false

    /**
     * 喂一个状态采样。调用方以约 1 秒的节拍调用（或状态变化时立刻调用），
     * 返回需要落盘的结算列表（通常为空）。
     *
     * [positionMs] 只用来识别「单曲循环重播 / 拖回开头」：进度大幅回跳
     * 视为新的一次收听，有效播放可以重新计数。
     */
    fun onSample(
        nowMs: Long,
        currentSong: Song?,
        isPlaying: Boolean,
        isCompleted: Boolean,
        positionMs: Long,
        durationMs: Long,
        speed: Float,
    ): List<Flush> {
        val flushes = mutableListOf<Flush>()

        // 切歌 / 停止 / 播完：先结算上一段
        val sameSong = currentSong != null && song != null &&
            currentSong.source == song!!.source && currentSong.id == song!!.id
        if (!sameSong || isCompleted) {
            flushPending(flushes)
            resetSession()
            if (currentSong == null || isCompleted) {
                lastTickMs = nowMs
                return flushes
            }
            song = currentSong
            this.durationMs = durationMs
            lastPositionMs = positionMs
            lastTickMs = nowMs
            return flushes
        }

        // 同一首：先按墙钟累计（只在真的出声时）
        val last = lastTickMs
        if (isPlaying && last != null && nowMs > last) {
            val wallDelta = (nowMs - last).coerceAtMost(MAX_TICK_WALL_MS)
            val mediaDelta = (wallDelta * speed.coerceIn(0.25f, 4f)).toLong()
            sessionListenedMs += mediaDelta
            pendingMs += mediaDelta
        }
        lastTickMs = nowMs
        if (durationMs > 0L) this.durationMs = durationMs

        // 进度大幅回跳（单曲循环重播 / 拖回开头）：结算后开新的一次收听
        if (positionMs < lastPositionMs - REPLAY_JUMP_MS) {
            flushPending(flushes)
            sessionListenedMs = 0L
            effectiveCounted = false
        }
        lastPositionMs = positionMs

        if (!isPlaying) {
            // 暂停即结算尾巴：用户可能就此关掉 App
            flushPending(flushes)
            return flushes
        }

        val crossed = !effectiveCounted &&
            ListeningStatsLogic.isEffectivePlay(sessionListenedMs, this.durationMs)
        if (crossed) {
            effectiveCounted = true
            flushPending(flushes, effectivePlay = true)
        } else if (pendingMs >= CHECKPOINT_MS) {
            flushPending(flushes)
        }
        return flushes
    }

    /** 进程/界面销毁前把尾巴结算掉 */
    fun finish(): List<Flush> {
        val flushes = mutableListOf<Flush>()
        flushPending(flushes)
        resetSession()
        return flushes
    }

    private fun flushPending(out: MutableList<Flush>, effectivePlay: Boolean = false) {
        val current = song ?: return
        if (pendingMs <= 0L && !effectivePlay) return
        out += Flush(
            song = current,
            listenedDeltaMs = pendingMs,
            effectivePlay = effectivePlay,
        )
        pendingMs = 0L
    }

    private fun resetSession() {
        song = null
        durationMs = 0L
        sessionListenedMs = 0L
        pendingMs = 0L
        effectiveCounted = false
        lastPositionMs = 0L
    }

    companion object {
        /** 未结算时长达到这个量就落一次盘（不是每 tick 写） */
        const val CHECKPOINT_MS = 30_000L

        /** 单 tick 墙钟增量上限：采样节拍 1 秒，超过说明进程被冻结过 */
        const val MAX_TICK_WALL_MS = 5_000L

        /** 进度回跳超过这个量视为重播 */
        const val REPLAY_JUMP_MS = 5_000L
    }
}

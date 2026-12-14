package com.yieyu.core.player.playback

import kotlin.math.abs

/**
 * Seek 防回跳的呈现门（纯逻辑，无 Android 依赖）。
 *
 * 病根：seek 下发是异步的，ExoPlayer 的 currentPosition 在落地前一段
 * 时间仍报 seek 前的旧位置。进度 tick 若把采样原样写回进度流，界面
 * 就先跳回旧位置、落地后再跳到目标——用户看到的「拖完回跳」。
 *
 * 门的口径：[begin] 登记一次 seek（owner = 队列下标|平台|id，与
 * MediaItem 的 mediaId 同形，同一首歌在队列里出现两次也不串），
 * [present] 在采样落进目标容差内之前只呈现目标；采样落地（容差内）、
 * 超时、或 owner 变化（切歌）任一成立就交还采样。超时交还是兜底：
 * seek 落点远超容差（个别格式关键帧落点偏）或 seek 根本没落地时，
 * 不能把界面永远钉在一个假位置上。
 *
 * 代次：每次 [begin] 代次递增，[invalidate] 只清同代次的门——旧 seek
 * 的迟到失效通知（回调/清理）不能把新 seek 的门误清。
 *
 * 线程：与播放器同主线程亲和，内部不做同步。
 */
class SeekPresentationGate {

    private data class Pending(
        val generation: Long,
        val owner: String?,
        val targetMs: Long,
        val deadlineMs: Long,
    )

    private var pending: Pending? = null

    /** 当前代次（每次 [begin] 递增）；失效通知带代次来对账 */
    var generation: Long = 0L
        private set

    /** 登记一次 seek，返回本代次。目标先呈现，采样随后对账。 */
    fun begin(owner: String?, targetMs: Long, nowMs: Long): Long {
        generation++
        pending = Pending(
            generation = generation,
            owner = owner,
            targetMs = targetMs.coerceAtLeast(0L),
            deadlineMs = nowMs + TIMEOUT_MS,
        )
        return generation
    }

    /**
     * 采样呈现：无待落地 seek 时原样返回；有则按容差/超时/owner
     * 判定交还，未交还时呈现 seek 目标。
     */
    fun present(owner: String?, sampledMs: Long, nowMs: Long): Long {
        val current = pending ?: return sampledMs
        val landed = abs(sampledMs - current.targetMs) <= TOLERANCE_MS
        val handedBack = owner != current.owner || nowMs >= current.deadlineMs || landed
        pending = current.takeUnless { handedBack }
        return sampledMs.takeIf { handedBack } ?: current.targetMs
    }

    /** 只失效同代次的门；旧代次通知对新 seek 无效 */
    fun invalidate(generation: Long) {
        pending = pending?.takeUnless { it.generation == generation }
    }

    /** 无条件交还（停播/释放/换队列时） */
    fun clear() {
        pending = null
    }

    companion object {
        /**
         * 落地容差：采样进入目标 ±此值即认落地。tick 250ms 一帧、
         * 最高倍速下每帧推进也远小于容差窗宽，不会跳过窗口；
         * 容差内的落点偏差界面上不可见。
         */
        const val TOLERANCE_MS = 1_500L

        /** 超时交还：seek 三秒还没落进容差，认采样是真相 */
        const val TIMEOUT_MS = 3_000L
    }
}

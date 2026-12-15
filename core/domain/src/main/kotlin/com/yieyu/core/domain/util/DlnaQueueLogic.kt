package com.yieyu.core.domain.util

import com.yieyu.core.domain.util.DlnaProtocol.TransportState

/** DLNA 队列连续投屏的纯判定（可单测）：远程播完没有、下一首是谁、轮询多勤、投之前要警告什么、
 * 停投回本机怎么向用户交代误差。 */
object DlnaQueueLogic {

    /** 与主播放器 PlayMode 对齐的投屏续播模式（domain 不依赖 player 枚举） */
    enum class CastPlayMode { SEQUENCE, LIST_LOOP, SINGLE_LOOP, SHUFFLE }

    /** 下一首下标；null = 队列播完（顺序模式到队尾）。 */
    fun nextIndex(
        currentIndex: Int,
        queueSize: Int,
        mode: CastPlayMode,
        shuffleCandidate: Int = -1,
    ): Int? = queueSize.takeIf { it > 0 }?.let { size ->
        val current = currentIndex.coerceIn(0, size - 1)
        when (mode) {
            CastPlayMode.SINGLE_LOOP -> current
            CastPlayMode.SEQUENCE -> (current + 1).takeIf { it < size }
            CastPlayMode.LIST_LOOP -> (current + 1) % size
            CastPlayMode.SHUFFLE -> {
                // size == 1 时 candidate == current == 0，顺延式自然落回 0
                val candidate = shuffleCandidate.mod(size)
                (candidate + (candidate == current).asBit()) % size
            }
        }
    }

    /** 一次远程状态采样。[positionMs]/[durationMs] 为 -1 = 渲染器没给。[
     * trackAgeMs] 是这一首投出去多久了（防刚投就误判播完）。 */
    data class RemoteSample(
        val state: TransportState,
        val positionMs: Long = -1L,
        val durationMs: Long = -1L,
        val trackAgeMs: Long = 0L,
    )

    enum class AdvanceDecision {
        /** 还没播完 / 暂停中 / 状态不明：继续等 */
        WAIT,

        /** 确认播完：切下一首（同一首只裁决一次，防重复跳曲） */
        ADVANCE,
    }

    /** 刚投出去的保护期：这段时间内 STOPPED 多半是渲染器还没起播 */
    const val MIN_TRACK_AGE_MS = 8_000L

    /** 播完判定器（每投一首 [reset] 一次）。 */
    class EndDetector {
        private var sawPlaying = false
        private var latched = false

        fun reset() {
            sawPlaying = false
            latched = false
        }


        fun onSample(sample: RemoteSample): AdvanceDecision {
            sawPlaying = sawPlaying || sample.state == TransportState.PLAYING
            val endedByState = sample.state == TransportState.STOPPED ||
                sample.state == TransportState.NO_MEDIA
            val endedByPosition = sample.state == TransportState.PLAYING &&
                sample.durationMs > 0L &&
                sample.positionMs >= sample.durationMs - END_POSITION_TOLERANCE_MS
            // 推进状态机：已锁存/未见播放/曲龄太小/未结束都等待
            val decision = listOfNotNull(
                AdvanceDecision.WAIT.takeIf {
                    latched || !sawPlaying ||
                        sample.trackAgeMs < MIN_TRACK_AGE_MS ||
                        (!endedByState && !endedByPosition)
                },
                AdvanceDecision.ADVANCE,
            ).first()
            latched = latched || decision == AdvanceDecision.ADVANCE
            return decision
        }

        private companion object {
            const val END_POSITION_TOLERANCE_MS = 1_000L
        }
    }

    /** 轮询间隔（省电）：离播完越远查得越稀，临近结尾加密以便及时续播；暂停时最稀（状态不会自己变），
     * 状态不明取中间值。轮询只在投屏激活时跑，停投即停，不常驻耗电。 */
    fun pollIntervalMs(
        state: TransportState,
        positionMs: Long,
        durationMs: Long,
    ): Long = when (state) {
        TransportState.PAUSED -> 8_000L
        TransportState.PLAYING -> {
            val remaining = (durationMs - positionMs)
                .takeIf { durationMs > 0L && positionMs >= 0L }
                ?: Long.MAX_VALUE
            when {
                remaining <= 15_000L -> 2_000L
                remaining <= 45_000L -> 3_500L
                else -> 5_000L
            }
        }
        TransportState.TRANSITIONING -> 2_000L
        else -> 3_000L
    }

    /** 轮询连续失败后的退避间隔（电视关机/断网时别高频敲） */
    const val POLL_FAILURE_BACKOFF_MS = 15_000L

    /** 连续失败几次后向用户明示「可能已断开」（状态保留、不假装还在播） */
    const val POLL_FAILURE_NOTICE_THRESHOLD = 3

    /** 投屏前警告（提前说，不等电视没声音了才猜）：本地文件/非 http 直链返回 [CastWarning.
     * blocked] 原因（投不了）；防盗链请求头、电视常不支持的格式返回提示（能投、但可能没声）。 */
    data class CastWarning(
        val blockedReason: String?,
        val caution: String?,
    )

    fun castWarning(url: String, hasHeaders: Boolean): CastWarning {
        url.takeIf {
            it.startsWith("http://") || it.startsWith("https://")
        } ?: return CastWarning(
            blockedReason = "这首是本地文件，渲染器够不着本机文件，无法投屏；" +
                "播一首在线歌曲再试",
            caution = null,
        )
        val cautions = mutableListOf<String>()
        "这首歌的直链带防盗链请求头，渲染器带不上，若电视没声音多半是被源站拒了"
            .takeIf { hasHeaders }?.let { cautions += it }
        when (DlnaProtocol.mimeForUrl(url)) {
            "audio/flac" ->
                cautions += "这首是 FLAC，部分电视/音箱不支持该格式，可能没声音"
            "audio/x-ms-wma" ->
                cautions += "这首是 WMA，多数电视/音箱不支持该格式，可能没声音"
            "audio/ogg" ->
                cautions += "这首是 OGG/Opus，部分电视/音箱不支持该格式，可能没声音"
        }
        return CastWarning(
            blockedReason = null,
            caution = cautions.takeIf { it.isNotEmpty() }?.joinToString("；"),
        )
    }

    /** 停投回本机的交代文案：对齐到哪首、什么进度、误差多大。[sampleAgeMs] 是远程进度采样距今多久（新鲜采样约 0，
     * 用上次轮询值时就是轮询间隔量级），误差如实写进文案，不假装帧级对齐（本机还要重新解析/缓冲）。 */
    fun handoffNote(
        title: String,
        positionMs: Long,
        sampleAgeMs: Long,
        resumeLocal: Boolean,
    ): String {
        val position = "进度约 ${formatClock(positionMs)}"
            .takeIf { positionMs >= 0L }
            ?: "渲染器没给进度，本机从这首开头播"
        val errorSeconds = (sampleAgeMs.coerceAtLeast(0L) + 999L) / 1_000L + 1L
        val action = listOf("已回本机（保持暂停）", "已回本机续播")[resumeLocal.asBit()]
        return "$action：《$title》$position" +
            "（远程采样与本机缓冲合计误差约 ±$errorSeconds 秒）"
    }

    private fun formatClock(ms: Long): String {
        val totalSec = (ms / 1_000L).coerceAtLeast(0L)
        return "%d:%02d".format(totalSec / 60, totalSec % 60)
    }
}

package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.model.Song
import kotlinx.coroutines.flow.StateFlow

/**
 * 本地听歌统计。只存聚合（按歌/按天），不存逐次事件，不联网、不上传。
 *
 * 写入口只有一个 [recordListening]，调用方（播放记录器）负责节流：
 * 切歌/暂停结算 + 每 30 秒检查点，绝不每 tick 写。
 */
interface ListeningStatsRepository {

    val snapshot: StateFlow<ListeningStatsSnapshot>

    /**
     * 结算一段收听。[dayStartMs] 是本地当天 00:00，[effectivePlay]
     * 表示这段里包含一次刚跨过门槛的有效播放（判定见 ListeningStatsLogic）。
     */
    fun recordListening(
        song: Song,
        listenedDeltaMs: Long,
        effectivePlay: Boolean,
        dayStartMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        /** 本地小时 0..23（深夜/清晨成就用）；-1 = 未知，不记时段 */
        hourOfDay: Int = -1,
    )

    /** 清空全部统计（统计页的「清空」） */
    fun clear()
}

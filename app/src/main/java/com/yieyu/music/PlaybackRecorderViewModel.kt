package com.yieyu.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.network.source.QqListeningReporter
import com.yieyu.core.domain.repository.ListeningStatsRepository
import com.yieyu.core.domain.util.StatsSessionTracker
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Calendar
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.yieyu.core.ui.AppPrefs

/** 播放记录器：没有界面，只在根布局里挂一次。为什么不写在歌单页里：歌单页不开着的时候，用户照样在听歌，
 * "最近播放"应该照记不误。 */
@HiltViewModel
class PlaybackRecorderViewModel @Inject constructor(
    player: MusicPlayer,
    private val library: LibraryRepository,
    private val listeningStats: ListeningStatsRepository,
    private val qqListening: QqListeningReporter,
) : ViewModel() {

    /** 听歌统计的会话折算（纯状态机，结算时机见 StatsSessionTracker） */
    private val statsTracker = StatsSessionTracker()

    /** 本次播放会话已记录的键；歌曲完成/停止后清掉，重播能再记 */
    private var lastRecordedKey: String? = null
    private var lastPositionMs: Long = 0L

    override fun onCleared() {
        // 把未结算的收听尾巴落盘，别让最后一段白听
        runCatching { flushStats(statsTracker.finish()) }
        super.onCleared()
    }

    init {
        viewModelScope.launch {
            player.state.collect { state ->
                val song = state.currentSong
                    ?.takeIf { !state.isCompleted }
                    ?: run {
                        lastRecordedKey = null
                        return@collect
                    }
                state.isPlaying.takeUnless { it }?.let { _ -> return@collect }
                // 单曲循环重播没有完成态：进度大幅回跳视为新一轮播放
                (state.positionMs < lastPositionMs - 5_000L).takeIf { it }?.let { _ ->
                    lastRecordedKey = null
                }
                lastPositionMs = state.positionMs
                val key = "${song.source.name}|${song.id}|${state.index}"
                (key == lastRecordedKey).takeIf { it }?.let { _ -> return@collect }
                try {
                    library.recordPlayed(song)
                    // 成功后才记键：抛异常时下次 tick 还能重试，收集协程也不能死
                    lastRecordedKey = key
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 记录失败不影响播放
                }
            }
        }

        // ---- 听歌统计 ----播放中 1 秒采样一次喂给折算器；落盘只发生在跨过有效门槛 /每累计 30 秒
        // / 切歌暂停时（见 StatsSessionTracker），不每 tick 写。
        viewModelScope.launch {
            fun sampleOnce(isPlaying: Boolean) {
                val state = player.state.value
                flushStats(
                    statsTracker.onSample(
                        nowMs = System.currentTimeMillis(),
                        currentSong = state.currentSong,
                        isPlaying = isPlaying,
                        isCompleted = state.isCompleted,
                        // 逐 tick 进度在独立流里（状态里的 positionMs 是事件级快照，
                        // 会掩盖重播时的进度回跳，不能取 max）
                        positionMs = player.positionMs.value,
                        durationMs = maxOf(
                            state.durationMs,
                            state.currentSong?.durationMs ?: 0L,
                        ),
                        speed = state.speed,
                    ),
                )
            }
            var pollJob: kotlinx.coroutines.Job? = null
            player.state.map { it.isPlaying }.distinctUntilChanged()
                .collect { playing ->
                    pollJob?.cancel()
                    sampleOnce(isPlaying = false)
                    pollJob = playing.takeIf { it }?.let {
                        launch {
                            while (true) {
                                kotlinx.coroutines.delay(STATS_TICK_MS)
                                sampleOnce(isPlaying = true)
                            }
                        }
                    }
                }
        }

        // ---- QQ「我在听歌」状态同步 ----播 QQ 歌且开关开着才上报：
        // 切歌即报、播放中 30 秒续报保鲜、seek 跳变防抖后立刻重报对齐落点
        // （含暂停拖动），停播/切走就停报等服务端过期。失败静默。
        viewModelScope.launch {
            var syncJob: kotlinx.coroutines.Job? = null
            var syncKey: String? = null
            player.state.collect { state ->
                val song = state.currentSong
                    ?.takeIf { it.source == MusicPlatform.QQ && !state.isCompleted }
                val key = song?.let { "${it.id}|${state.index}" }
                (key == syncKey).takeIf { it }?.let { _ -> return@collect }
                syncKey = key
                syncJob?.cancel()
                syncJob = song?.let { target ->
                    launch { qqListeningLoop(player, target) }
                }
            }
        }
    }

    /** 单曲状态同步循环：1 秒采样进度判 seek，防抖合并来回拖动，
     * 以最后落点为准立刻上报，不等 30 秒续报。 */
    private suspend fun qqListeningLoop(player: MusicPlayer, song: Song) {
        var lastReportAtMs = 0L
        var lastPositionMs = player.positionMs.value
        var seekPendingSinceMs: Long? = null
        while (true) {
            val now = System.currentTimeMillis()
            val positionMs = player.positionMs.value
            val playing = player.state.value.isPlaying
            val jumped = qqSeekJumped(
                lastPositionMs = lastPositionMs,
                positionMs = positionMs,
                playing = playing,
            )
            seekPendingSinceMs = when {
                jumped -> now
                else -> seekPendingSinceMs
            }
            lastPositionMs = positionMs
            val due = qqListeningDue(
                nowMs = now,
                lastReportAtMs = lastReportAtMs,
                seekPendingSinceMs = seekPendingSinceMs,
                playing = playing,
                enabled = AppPrefs.state.value.qqListeningSyncEnabled,
            )
            due.takeIf { it }?.let { _ ->
                lastReportAtMs = now
                seekPendingSinceMs = null
                runCatching { qqListening.report(song) }
            }
            kotlinx.coroutines.delay(QQ_SYNC_TICK_MS)
        }
    }

    private fun flushStats(flushes: List<StatsSessionTracker.Flush>) {
        flushes.isEmpty().takeIf { it }?.let { _ -> return }
        val now = System.currentTimeMillis()
        val dayStart = localDayStartMs(now)
        // 本地小时随结算一起记：深夜/清晨成就的真实数据源
        val hourOfDay = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        for (flush in flushes) {
            try {
                listeningStats.recordListening(
                    song = flush.song,
                    listenedDeltaMs = flush.listenedDeltaMs,
                    effectivePlay = flush.effectivePlay,
                    dayStartMs = dayStart,
                    nowMs = now,
                    hourOfDay = hourOfDay,
                )
            } catch (_: Exception) {
                // 统计落盘失败不影响播放
            }
        }
    }

    private companion object {
        const val STATS_TICK_MS = 1_000L
        const val QQ_SYNC_TICK_MS = 250L
    }
}

/** 本地时区当天 00:00（统计按天分桶用） */
private fun localDayStartMs(nowMs: Long): Long {
    val calendar = Calendar.getInstance()
    calendar.timeInMillis = nowMs
    calendar.set(Calendar.HOUR_OF_DAY, 0)
    calendar.set(Calendar.MINUTE, 0)
    calendar.set(Calendar.SECOND, 0)
    calendar.set(Calendar.MILLISECOND, 0)
    return calendar.timeInMillis
}

/** seek 跳变判定（纯逻辑单测）：采样间隔 250ms，正常播放进度增量约 250ms；
 * 与预期差超过 3 秒即拖动落点，暂停时进度动了就是拖动。 */
internal fun qqSeekJumped(
    lastPositionMs: Long,
    positionMs: Long,
    playing: Boolean,
): Boolean {
    val expectedMs = lastPositionMs + listOf(0L, 250L)[playing.asBit()]
    return kotlin.math.abs(positionMs - expectedMs) > 3_000L
}


/** 是否该上报（纯逻辑单测）：开关关永不报；seek 防抖 800ms 后立刻报
 * （来回拖以最后落点为准，含暂停拖动）；否则播放中每 30 秒续报保鲜，
 * 首报 lastReportAtMs=0 天然到期。 */
internal fun qqListeningDue(
    nowMs: Long,
    lastReportAtMs: Long,
    seekPendingSinceMs: Long?,
    playing: Boolean,
    enabled: Boolean,
): Boolean = enabled && when {
    seekPendingSinceMs != null -> nowMs - seekPendingSinceMs >= 800L
    else -> playing && nowMs - lastReportAtMs >= 30_000L
}

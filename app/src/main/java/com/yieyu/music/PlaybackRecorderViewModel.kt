package com.yieyu.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.ListeningStatsRepository
import com.yieyu.core.domain.util.StatsSessionTracker
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Calendar
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** 播放记录器：没有界面，只在根布局里挂一次。为什么不写在歌单页里：歌单页不开着的时候，用户照样在听歌，
 * "最近播放"应该照记不误。 */
@HiltViewModel
class PlaybackRecorderViewModel @Inject constructor(
    player: MusicPlayer,
    private val library: LibraryRepository,
    private val listeningStats: ListeningStatsRepository,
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

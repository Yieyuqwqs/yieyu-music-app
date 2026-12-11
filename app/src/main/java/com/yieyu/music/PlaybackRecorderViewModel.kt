package com.yieyu.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.nativebridge.SpectrumAudioProcessor
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.ListeningStatsRepository
import com.yieyu.core.domain.util.StatsSessionTracker
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Calendar
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * 播放记录器：没有界面，只在根布局里挂一次。
 *
 * 为什么不写在歌单页里：歌单页不开着的时候，用户照样在听歌，
 * "最近播放"应该照记不误。放在根布局才能覆盖全 App 的播放行为。
 *
 * 记录口径：**真的出声了**才记（isPlaying），按「平台|id|队列下标」去重——
 * 仅 setQueue 待播、冷启动恢复、加载失败被跳过的歌不进最近播放；
 * 同一首歌在队列里出现两次、单曲循环重播、播完重播都要各记一条。
 */
@HiltViewModel
class PlaybackRecorderViewModel @Inject constructor(
    player: MusicPlayer,
    private val library: LibraryRepository,
    private val downloads: DownloadRepository,
    private val listeningStats: ListeningStatsRepository,
) : ViewModel() {

    /** 听歌统计的会话折算（纯状态机，结算时机见 StatsSessionTracker） */
    private val statsTracker = StatsSessionTracker()

    /** 本次播放会话已记录的键；歌曲完成/停止后清掉，重播能再记 */
    private var lastRecordedKey: String? = null
    private var lastPositionMs: Long = 0L

    /** 诊断日志串行写队列：单协程消费，行序不乱、队列有界 */
    private val diagnosticChannel = Channel<String>(capacity = 256)

    private val debugSink: (String) -> Unit = { message ->
        diagnosticChannel.trySend("[tap] $message")
    }

    override fun onCleared() {
        // 把未结算的收听尾巴落盘，别让最后一段白听
        runCatching { flushStats(statsTracker.finish()) }
        // 只清自己装的钩子：新旧实例重叠时旧实例不能清掉新实例的 sink
        if (SpectrumAudioProcessor.debugSink === debugSink) {
            SpectrumAudioProcessor.debugSink = null
        }
        diagnosticChannel.close()
        super.onCleared()
    }

    init {
        // 音频抽头的自检输出接到同一个 SAF 日志文件：
        // 以后再有"加了抽头就没声音"的情况，日志里能直接看到
        // configure 的格式、每块多少字节、增益是多少。
        SpectrumAudioProcessor.debugSink = debugSink

        viewModelScope.launch(Dispatchers.IO) {
            for (line in diagnosticChannel) {
                try {
                    downloads.writeDiagnostic(line)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 写失败静默，不能影响播放，也不能让消费协程死亡
                }
            }
        }

        viewModelScope.launch {
            player.state.collect { state ->
                val song = state.currentSong
                if (song == null || state.isCompleted) {
                    lastRecordedKey = null
                    return@collect
                }
                if (!state.isPlaying) return@collect
                // 单曲循环重播没有完成态：进度大幅回跳视为新一轮播放
                if (state.positionMs < lastPositionMs - 5_000L) {
                    lastRecordedKey = null
                }
                lastPositionMs = state.positionMs
                val key = "${song.source.name}|${song.id}|${state.index}"
                if (key == lastRecordedKey) return@collect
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

        // ---- 听歌统计 ----
        // 1 秒采样一次播放状态喂给折算器；落盘只发生在跨过有效门槛 /
        // 每累计 30 秒 / 切歌暂停时（见 StatsSessionTracker），不每 tick 写。
        viewModelScope.launch {
            while (true) {
                val state = player.state.value
                val flushes = statsTracker.onSample(
                    nowMs = System.currentTimeMillis(),
                    currentSong = state.currentSong,
                    isPlaying = state.isPlaying,
                    isCompleted = state.isCompleted,
                    // 逐 tick 进度在独立流里（状态里的 positionMs 是事件级快照，
                    // 会掩盖重播时的进度回跳，不能取 max）
                    positionMs = player.positionMs.value,
                    durationMs = maxOf(state.durationMs, state.currentSong?.durationMs ?: 0L),
                    speed = state.speed,
                )
                flushStats(flushes)
                kotlinx.coroutines.delay(STATS_TICK_MS)
            }
        }

        // ---- 播放诊断 ----
        // 设备上没有 adb / Shizuku / logcat，唯一能拿到的证据是文件。
        // 用户选定的下载目录（SAF）是唯一"我们有写权限、用户能看、我也能读"的位置，
        // 所以把播放状态机的变化追加到 playback-log.txt。写失败一律静默，不能影响播放。
        diagnosticChannel.trySend("=== recorder start ===")
        viewModelScope.launch {
            var lastKey = ""
            player.state.collect { state ->
                // 位置每 500ms 变一次，不参与去重，否则日志会被刷爆
                val key = listOf(
                    state.currentSong?.let { "${it.source.name}|${it.id}" },
                    state.index,
                    state.isPlaying,
                    state.playWhenReady,
                    state.isBuffering,
                    state.isCompleted,
                    state.quality,
                    state.actualQuality,
                    state.playMode,
                    state.error,
                ).joinToString("|")
                if (key == lastKey) return@collect
                lastKey = key
                val line = "song=${state.currentSong?.id ?: "-"} " +
                    "idx=${state.index} " +
                    "playing=${state.isPlaying} want=${state.playWhenReady} " +
                    "buffering=${state.isBuffering} " +
                    "completed=${state.isCompleted} pos=${state.positionMs} dur=${state.durationMs} " +
                    "q=${state.quality.label} actual=${state.actualQuality?.label ?: "-"} " +
                    "err=${state.error ?: "-"}"
                diagnosticChannel.trySend(line)
            }
        }
    }

    private fun flushStats(flushes: List<StatsSessionTracker.Flush>) {
        if (flushes.isEmpty()) return
        val now = System.currentTimeMillis()
        val dayStart = localDayStartMs(now)
        for (flush in flushes) {
            try {
                listeningStats.recordListening(
                    song = flush.song,
                    listenedDeltaMs = flush.listenedDeltaMs,
                    effectivePlay = flush.effectivePlay,
                    dayStartMs = dayStart,
                    nowMs = now,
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

package com.yieyu.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.nativebridge.SpectrumAudioProcessor
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 播放记录器：没有界面，只在根布局里挂一次。
 *
 * 为什么不写在歌单页里：歌单页不开着的时候，用户照样在听歌，
 * "最近播放"应该照记不误。放在根布局才能覆盖全 App 的播放行为。
 *
 * 只在**歌变化**时记一条，不按状态发射次数记——否则暂停/继续、进度更新都会刷一遍记录。
 */
@HiltViewModel
class PlaybackRecorderViewModel @Inject constructor(
    player: MusicPlayer,
    private val library: LibraryRepository,
    private val downloads: DownloadRepository,
) : ViewModel() {

    private var lastRecordedId: String? = null

    override fun onCleared() {
        // 静态钩子必须清掉，否则 ViewModel 泄漏
        SpectrumAudioProcessor.debugSink = null
        super.onCleared()
    }

    init {
        // 音频抽头的自检输出接到同一个 SAF 日志文件：
        // 以后再有"加了抽头就没声音"的情况，日志里能直接看到
        // configure 的格式、每块多少字节、增益是多少。
        SpectrumAudioProcessor.debugSink = { message ->
            viewModelScope.launch(Dispatchers.IO) { downloads.writeDiagnostic("[tap] $message") }
        }

        viewModelScope.launch {
            player.state
                .map { it.currentSong }
                .distinctUntilChanged()
                .collect { song ->
                    val id = song?.id ?: return@collect
                    if (id == lastRecordedId) return@collect
                    lastRecordedId = id
                    library.recordPlayed(song)
                }
        }

        // ---- 播放诊断 ----
        // 设备上没有 adb / Shizuku / logcat，唯一能拿到的证据是文件。
        // 用户选定的下载目录（SAF）是唯一"我们有写权限、用户能看、我也能读"的位置，
        // 所以把播放状态机的变化追加到 playback-log.txt。写失败一律静默，不能影响播放。
        viewModelScope.launch(Dispatchers.IO) {
            downloads.writeDiagnostic("=== recorder start ===")
        }
        viewModelScope.launch {
            var lastKey = ""
            player.state.collect { state ->
                // 位置每 500ms 变一次，不参与去重，否则日志会被刷爆
                val key = listOf(
                    state.currentSong?.id,
                    state.isPlaying,
                    state.isBuffering,
                    state.isCompleted,
                    state.error,
                ).joinToString("|")
                if (key == lastKey) return@collect
                lastKey = key
                val line = "song=${state.currentSong?.id ?: "-"} " +
                    "playing=${state.isPlaying} buffering=${state.isBuffering} " +
                    "completed=${state.isCompleted} pos=${state.positionMs} dur=${state.durationMs} " +
                    "q=${state.quality.label} err=${state.error ?: "-"}"
                viewModelScope.launch(Dispatchers.IO) { downloads.writeDiagnostic(line) }
            }
        }
    }
}

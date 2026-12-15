package com.yieyu.music

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SmartPlaylists
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.util.EmotionCurve
import com.yieyu.core.domain.util.TunerLogic
import com.yieyu.core.nativebridge.AnalyzerSnapshot
import com.yieyu.core.nativebridge.NativeEmotionCurve
import com.yieyu.core.nativebridge.NativeMetronome
import com.yieyu.core.nativebridge.NativeTuner
import com.yieyu.core.player.DjDeck
import com.yieyu.core.player.DjPlayer
import com.yieyu.core.player.DjState
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.NowPlayingLyric
import com.yieyu.core.player.NowPlayingLyricStore
import com.yieyu.core.player.PlaybackState
import com.yieyu.core.player.WaveformState
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 情绪曲线页状态：输入分段 + 内核融合结果 + 覆盖如实标注 */
data class EmotionUiState(
    val song: Song? = null,
    val durationMs: Long = 0L,
    val inputs: EmotionCurve.Inputs? = null,
    val curve: NativeEmotionCurve.Curve? = null,
    val lyricLoading: Boolean = false,
    val lyricFailed: Boolean = false,
    val bpm: Float? = null,
    /** so 不可用：不画假曲线 */
    val nativeUnavailable: Boolean = false,
)

/** 调音器状态 */
data class TunerUiState(
    val running: Boolean = false,
    val hz: Float = 0f,
    val clarity: Float = 0f,
    val rms: Float = 0f,
    val a4Hz: Float = TunerLogic.DEFAULT_A4,
    val instrumentIndex: Int = 0,
    val error: String? = null,
) {
    val reading: TunerLogic.NoteReading?
        get() = TunerLogic.reading(hz, a4Hz)
    val instrument: TunerLogic.Instrument
        get() = TunerLogic.INSTRUMENTS[instrumentIndex.coerceIn(
            0, TunerLogic.INSTRUMENTS.lastIndex,
        )]
    val nearestString: TunerLogic.StringTarget?
        get() = TunerLogic.nearestString(instrument, hz, a4Hz)
}

/** 节拍器状态 */
data class MetronomeUiState(
    val running: Boolean = false,
    val bpm: Float = 120f,
    val beatsPerBar: Int = 4,
    val volume: Float = 0.8f,
    val beatInBar: Int = -1,
    val beatPhase: Float = 0f,
    /** 本轮点按测 BPM 已点的下数；测出 BPM 后直接写进 [bpm] */
    val tapCount: Int = 0,
    val error: String? = null,
)

/** 专业工具大板块 ViewModel：歌词情绪曲线 / DJ 双碟 / 调音器+节拍器 /频谱相位分析仪。 */
@HiltViewModel
class ProToolsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val player: MusicPlayer,
    private val library: LibraryRepository,
    private val lyricStore: NowPlayingLyricStore,
    private val djPlayer: DjPlayer,
) : ViewModel() {

    val playbackState: StateFlow<PlaybackState> = player.state
    val positionMs: StateFlow<Long> = player.positionMs
    val waveform: StateFlow<WaveformState> = player.waveform
    val spectrum: StateFlow<FloatArray> = player.spectrum
    val librarySnapshot: StateFlow<LibrarySnapshot> = library.snapshot
    val djState: StateFlow<DjState> = djPlayer.state

    fun pool(): List<Song> = SmartPlaylists.pool(library.snapshot.value)

    fun seekTo(positionMs: Long) = player.seekTo(positionMs)

    // ------------------------------------------------------------ 情绪曲线

    private val _emotion = MutableStateFlow(EmotionUiState())
    val emotion: StateFlow<EmotionUiState> = _emotion.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                lyricStore.snapshot,
                player.waveform,
                player.state,
            ) { lyric, wave, playback -> Triple(lyric, wave, playback) }
                .collect { (lyric, wave, playback) ->
                    rebuildEmotion(lyric, wave, playback)
                }
        }
    }

    private fun rebuildEmotion(
        lyric: NowPlayingLyric,
        wave: WaveformState,
        playback: PlaybackState,
    ) {
        val duration = playback.durationMs.takeIf { it > 0L }
            ?: playback.currentSong?.durationMs ?: 0L
        val song = playback.currentSong?.takeIf { duration > 0L } ?: run {
            _emotion.value = EmotionUiState(song = playback.currentSong)
            return
        }
        val inputs = EmotionCurve.buildInputs(
            lines = lyric.lyric.lines,
            durationMs = duration,
            waveformPeaks = wave.peaks,
        )
        val bpm = playback.audioFeatures?.bpm
        val curve = NativeEmotionCurve.compute(
            valence = inputs.valence,
            arousal = inputs.arousal,
            energy = inputs.energy,
            bpm = bpm ?: 0f,
        )
        _emotion.value = EmotionUiState(
            song = song,
            durationMs = duration,
            inputs = inputs,
            curve = curve,
            lyricLoading = lyric.loading,
            lyricFailed = lyric.failed,
            bpm = bpm,
            nativeUnavailable = curve == null,
        )
    }

    // ------------------------------------------------------------ 分析仪

    private val _analyzer = MutableStateFlow<AnalyzerSnapshot?>(null)
    val analyzer: StateFlow<AnalyzerSnapshot?> = _analyzer.asStateFlow()
    private var analyzerJob: Job? = null

    /** 进分析仪页启动 15fps 轮询；离开页面 [stopAnalyzer] */
    fun startAnalyzer() {
        (analyzerJob?.isActive == true).takeIf { it }?.let { _ -> return }
        analyzerJob = viewModelScope.launch {
            while (isActive) {
                // 无新数据保留上一帧，不清零闪烁
                player.analyzerSnapshot()?.let { _analyzer.value = it }
                delay(ANALYZER_INTERVAL_MS)
            }
        }
    }

    fun stopAnalyzer() {
        analyzerJob?.cancel()
        analyzerJob = null
    }

    // ------------------------------------------------------------ DJ 双碟

    fun djLoad(deck: DjDeck, song: Song) = djPlayer.loadAndPlay(deck, song)
    fun djToggle(deck: DjDeck) = djPlayer.toggle(deck)
    fun djSeek(deck: DjDeck, positionMs: Long) = djPlayer.seekTo(deck, positionMs)
    fun djSetVolume(deck: DjDeck, volume: Float) = djPlayer.setDeckVolume(deck, volume)
    fun djSetCrossfader(x: Float) = djPlayer.setCrossfader(x)
    fun djSetTempo(deck: DjDeck, percent: Float) = djPlayer.setTempoPercent(deck, percent)
    fun djSync(deck: DjDeck): String = djPlayer.syncToOther(deck)
    fun djStopAll() = djPlayer.stopAll()
    fun djPauseBoth() = djPlayer.pauseBoth()

    // ------------------------------------------------------------ 调音器

    private val _tuner = MutableStateFlow(TunerUiState())
    val tuner: StateFlow<TunerUiState> = _tuner.asStateFlow()
    private var tunerJob: Job? = null
    @Volatile
    private var tunerStopRequested = false

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

    fun setA4(hz: Float) {
        _tuner.update { it.copy(a4Hz = hz.coerceIn(TunerLogic.A4_RANGE)) }
    }

    fun setInstrument(index: Int) {
        _tuner.update {
            it.copy(
                instrumentIndex = index.coerceIn(0, TunerLogic.INSTRUMENTS.lastIndex),
            )
        }
    }

    fun startTuner() {
        (_tuner.value.running || tunerJob?.isActive == true).takeIf { it }?.let { _ -> return }
        hasMicPermission().takeUnless { it }?.let { _ ->
            _tuner.update { it.copy(error = "还没有麦克风权限，授权后才能测音高") }
            return
        }
        tunerStopRequested = false
        _tuner.update { it.copy(running = true, error = null, hz = 0f) }
        tunerJob = viewModelScope.launch(Dispatchers.IO) { runTuner() }
    }

    fun stopTuner() {
        // 只置停止标志、running 由录音循环 finally 复位：立刻置 false 会让用户在旧循环退出前重启，
        // 旧循环随后把新会话的 running 误清、两支 AudioRecord 并存。
        tunerStopRequested = true
        _tuner.update { it.copy(hz = 0f, clarity = 0f, rms = 0f) }
    }

    /** 录音线程：44.1k 单声道，4096 帧窗 / 2048 步进喂 C++ YIN （贝斯低音 E1 也测得到），
     * 约 21fps 更新 UI 状态。 */
    private suspend fun runTuner() {
        val sampleRate = 44_100
        val frameSize = 4096
        val hop = 2048
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val recorder = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBuffer, frameSize * 4))
                .build()
        } catch (e: Exception) {
            tunerFailed("麦克风打开失败：${e.message ?: "未知错误"}")
            return
        }
        (recorder.state != AudioRecord.STATE_INITIALIZED).takeIf { it }?.let { _ ->
            recorder.release()
            tunerFailed("麦克风初始化失败，可能被其他应用占用")
            return
        }
        try {
            recorder.startRecording()
            val frame = FloatArray(frameSize)
            val hopBuffer = ShortArray(hop)
            var filled = 0
            while (!tunerStopRequested) {
                val read = recorder.read(hopBuffer, 0, hop)
                if (read <= 0) {
                    read.takeIf { it < 0 }
                        ?.let { tunerFailed("录音读取出错（$read）") }
                    break
                }
                System.arraycopy(frame, hop, frame, 0, frameSize - hop)
                for (i in 0 until read) {
                    frame[frameSize - hop + i] = hopBuffer[i] / 32768f
                }
                filled += read
                if (filled >= frameSize) {
                    val pitch = NativeTuner.detect(frame, sampleRate)
                    withContext(Dispatchers.Main) {
                        pitch?.let { detected ->
                            _tuner.update {
                                it.copy(
                                    hz = detected.hz,
                                    clarity = detected.clarity,
                                    rms = detected.rms,
                                    error = null,
                                )
                            }
                        } ?: _tuner.update {
                            it.copy(error = "音高内核不可用（so 未加载），调音器暂时不能用")
                        }
                    }
                    pitch ?: break
                }
            }
        } catch (e: Exception) {
            tunerStopRequested.takeUnless { it }
                ?.let { tunerFailed("调音器出错：${e.message ?: "未知错误"}") }
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
            withContext(Dispatchers.Main) {
                _tuner.update { it.copy(running = false) }
            }
        }
    }

    private suspend fun tunerFailed(message: String) {
        withContext(Dispatchers.Main) {
            _tuner.update { it.copy(running = false, error = message) }
        }
    }

    // ------------------------------------------------------------ 节拍器

    private val _metronome = MutableStateFlow(MetronomeUiState())
    val metronome: StateFlow<MetronomeUiState> = _metronome.asStateFlow()
    private var metronomeJob: Job? = null
    private var metronomeCore: NativeMetronome? = null
    @Volatile
    private var metronomeStopRequested = false

    /** 滑杆手动改 BPM：作废未测完的点按序列，免得下一下点按把旧节奏带回来 */
    fun setMetronomeBpm(bpm: Float) {
        tapTimesMs = emptyList()
        applyMetronomeBpm(bpm, tapCount = 0)
    }

    private fun applyMetronomeBpm(bpm: Float, tapCount: Int) {
        val clamped = bpm.coerceIn(NativeMetronome.MIN_BPM, NativeMetronome.MAX_BPM)
        _metronome.update { it.copy(bpm = clamped, tapCount = tapCount) }
        pushMetronomeParams()
    }

    private var tapTimesMs: List<Long> = emptyList()

    /** 点按测 BPM：跟着节拍连点，满 3 下起把测得 BPM 实时设进节拍器（运行中也不跳拍，内核改参即可）。 */
    fun tapTempo(nowMs: Long = SystemClock.elapsedRealtime()) {
        val continuing = tapTimesMs.lastOrNull()
            ?.let { nowMs - it <= TAP_MAX_GAP_MS } == true
        tapTimesMs = (tapTimesMs.takeIf { continuing }.orEmpty() + nowMs)
            .takeLast(TAP_KEEP)
        TunerLogic.tapTempoBpm(tapTimesMs)
            ?.let { applyMetronomeBpm(it, tapCount = tapTimesMs.size) }
            ?: _metronome.update { it.copy(tapCount = tapTimesMs.size) }
    }

    fun resetTapTempo() {
        tapTimesMs = emptyList()
        _metronome.update { it.copy(tapCount = 0) }
    }

    fun setMetronomeBeats(beatsPerBar: Int) {
        _metronome.update { it.copy(beatsPerBar = beatsPerBar.coerceIn(1, 12)) }
        pushMetronomeParams()
    }

    fun setMetronomeVolume(volume: Float) {
        _metronome.update { it.copy(volume = volume.coerceIn(0f, 1f)) }
        pushMetronomeParams()
    }

    private fun pushMetronomeParams() {
        val state = _metronome.value
        metronomeCore?.setParams(
            bpm = state.bpm,
            beatsPerBar = state.beatsPerBar,
            accentMask = TunerLogic.accentMask(state.beatsPerBar),
            volume = state.volume,
        )
    }

    fun startMetronome() {
        (_metronome.value.running || metronomeJob?.isActive == true).takeIf { it }?.let { _ -> return }
        val core = NativeMetronome(METRONOME_SAMPLE_RATE, channels = 1)
        core.isReady.takeUnless { it }?.let { _ ->
            core.close()
            _metronome.update {
                it.copy(error = "节拍器内核不可用（so 未加载），暂时不能用")
            }
            return
        }
        metronomeCore = core
        pushMetronomeParams()
        metronomeStopRequested = false
        _metronome.update { it.copy(running = true, error = null, beatInBar = -1) }
        core.start()
        metronomeJob = viewModelScope.launch(Dispatchers.IO) { runMetronome(core) }
    }

    fun stopMetronome() {
        // 同调音器：running 由渲染循环 finally 复位，防旧循环误清新会话状态
        metronomeStopRequested = true
        metronomeCore?.stop()
        tapTimesMs = emptyList()
        _metronome.update {
            it.copy(beatInBar = -1, beatPhase = 0f, tapCount = 0)
        }
    }

    /** AudioTrack 拉取线程：C++ 内核样本级排程渲染咔哒声，
     * 这里只搬运 PCM + 约 30fps 回报拍点给 UI 闪烁。 */
    private suspend fun runMetronome(core: NativeMetronome) {
        val minBuffer = AudioTrack.getMinBufferSize(
            METRONOME_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(METRONOME_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBuffer, METRONOME_CHUNK * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                _metronome.update {
                    it.copy(running = false, error = "音频输出打开失败：${e.message}")
                }
            }
            core.close()
            metronomeCore = metronomeCore.takeUnless { it === core }
            return
        }
        try {
            track.play()
            val buffer = ShortArray(METRONOME_CHUNK)
            var chunks = 0
            while (!metronomeStopRequested) {
                val rendered = core.render(buffer, METRONOME_CHUNK)
                if (rendered <= 0) break
                track.write(buffer, 0, rendered)
                chunks++
                (chunks % 2 == 0).takeIf { it }?.let { _ ->
                    val beat = core.beatState()
                    beat?.let { beat ->
                        withContext(Dispatchers.Main) {
                            _metronome.update {
                                it.copy(beatInBar = beat.beatInBar, beatPhase = beat.phase)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            metronomeStopRequested.takeUnless { it }?.let {
                withContext(Dispatchers.Main) {
                    _metronome.update {
                        it.copy(error = "节拍器出错：${e.message ?: "未知错误"}")
                    }
                }
            }
        } finally {
            runCatching { track.stop() }
            track.release()
            core.close()
            metronomeCore = metronomeCore.takeUnless { it === core }
            withContext(Dispatchers.Main) {
                _metronome.update { it.copy(running = false, beatInBar = -1) }
            }
        }
    }

    override fun onCleared() {
        stopAnalyzer()
        stopTuner()
        stopMetronome()
        super.onCleared()
    }

    private companion object {
        const val ANALYZER_INTERVAL_MS = 66L
        const val METRONOME_SAMPLE_RATE = 44_100
        const val METRONOME_CHUNK = 1024

        /** 点按间隔超过它（=30 BPM 的一拍）视为停手，下一轮重新测 */
        const val TAP_MAX_GAP_MS = 2_000L

        /** 只拿最近几下算中位数，节奏漂移时跟得上 */
        const val TAP_KEEP = 8
    }
}

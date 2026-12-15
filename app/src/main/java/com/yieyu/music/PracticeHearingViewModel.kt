package com.yieyu.music

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.DownloadState
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.StemModelTier
import com.yieyu.core.domain.model.StemPhase
import com.yieyu.core.domain.model.StemPlaybackChoice
import com.yieyu.core.domain.model.StemSeparation
import com.yieyu.core.domain.model.StemSourceKind
import com.yieyu.core.domain.model.StemTrack
import com.yieyu.core.domain.repository.AudioEffectSettings
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.LOCAL_SONG_ID_PREFIX
import com.yieyu.core.domain.repository.localUriString
import com.yieyu.core.domain.util.HearingCare
import com.yieyu.core.domain.util.LiveMode
import com.yieyu.core.domain.util.PitchDetection
import com.yieyu.core.domain.util.SingingScorer
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.NowPlayingLyric
import com.yieyu.core.player.NowPlayingLyricStore
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.RandomAccessFile
import javax.inject.Inject
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 「练歌与听力」大板块的接线：练歌（伴奏+录音+音高打分）/ 现场模式 /听力保护 / 听力测试个人 EQ。 */
@HiltViewModel
class PracticeHearingViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val player: MusicPlayer,
    private val audioEffectSettings: AudioEffectSettings,
    private val lyricStore: NowPlayingLyricStore,
    private val downloads: DownloadRepository,
) : ViewModel() {

    enum class HearingPhase { IDLE, PLAYING_TONE, AWAITING_ANSWER, DONE }

    data class UiState(
        // 当前曲（伴奏/和弦展示）
        val songTitle: String? = null,
        val songArtist: String? = null,
        val isPlaying: Boolean = false,
        val chordSummary: String? = null,
        // 练歌
        val accompanimentOn: Boolean = false,
        /** 一键 K歌组合模式（伴奏+大字歌词+录音）是否进行中 */
        val karaokeOn: Boolean = false,
        val vocalStrength: Float = 0.8f,
        val isRecording: Boolean = false,
        val recordElapsedSeconds: Float = 0f,
        val currentNote: String? = null,
        val currentCentsOff: Float? = null,
        val liveScore: Int? = null,
        val scoreResult: SingingScorer.Result? = null,
        val curve: List<SingingScorer.CurvePoint> = emptyList(),
        val hasRecording: Boolean = false,
        val isPlayingRecording: Boolean = false,
        // 现场模式
        val liveVenue: LiveMode.Venue? = null,
        val liveIntensity: Float = 0.6f,
        // 听力保护
        val hearingCapEnabled: Boolean = false,
        val hearingCapDb: Float = HearingCare.CAP_DEFAULT_DB,
        val systemVolumeRatio: Float = 0f,
        // 听力测试
        val hearingPhase: HearingPhase = HearingPhase.IDLE,
        val hearingFrequencyHz: Int? = null,
        val hearingLevelDb: Float = HearingCare.TONE_START_DB,
        val hearingProgressDone: Int = 0,
        val hearingProgressTotal: Int = HearingCare.TEST_FREQUENCIES_HZ.size,
        val thresholdsSummary: String? = null,
        val personalEqApplied: Boolean = false,
        val message: String? = null,
        // AI 分轨：当前曲来源/模型/任务/双轨就绪/播放选择
        val stemKind: StemSourceKind? = null,
        val stemChecking: Boolean = false,
        val stemModelReady: Boolean = false,
        val stemBusyPhase: StemPhase? = null,
        val stemProgress: Float = 0f,
        val stemReady: Boolean = false,
        val stemChoice: StemPlaybackChoice = StemPlaybackChoice.ORIGINAL,
        val stemError: String? = null,
    )

    private val _state = MutableStateFlow(loadInitial())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** K歌大字歌词数据源：与播放页/桌面歌词共用一份，不重复拉取 */
    val lyricSnapshot: StateFlow<NowPlayingLyric> = lyricStore.snapshot

    /** 逐 tick 进度（大字歌词当前行判定用，叶子节点单独收集） */
    val positionMs: StateFlow<Long> = player.positionMs

    private val prefs =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private var recordJob: Job? = null
    @Volatile private var stopRequested = false
    private var recordingPlayer: MediaPlayer? = null
    private var hearingSession: HearingCare.HearingTestSession? = null
    private var toneTrack: AudioTrack? = null
    private var stemOriginal: Song? = null
    private var stemSourceUri: Uri? = null
    private var stemReadyDir: File? = null
    private var stemSongKey: String? = null
    private var stemResolveJob: Job? = null
    private var stemJob: Job? = null

    init {
        viewModelScope.launch {
            player.state.collect { playback ->
                _state.update {
                    it.copy(
                        songTitle = playback.currentSong?.title,
                        songArtist = playback.currentSong?.artist,
                        isPlaying = playback.isPlaying,
                        chordSummary = playback.chordSummary,
                        accompanimentOn = playback.vocalMode == 1,
                        vocalStrength = playback.vocalStrength,
                        hearingCapEnabled = playback.hearingCapEnabled,
                        hearingCapDb = playback.hearingCapDb,
                    )
                }
                onSongChanged(playback.currentSong)
            }
        }
        refreshSystemVolume()
    }

    private fun loadInitial(): UiState {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val venueName = p.getString(KEY_LIVE_VENUE, null)
        return UiState(
            liveVenue = LiveMode.Venue.entries.firstOrNull { it.name == venueName },
            liveIntensity = p.getFloat(KEY_LIVE_INTENSITY, 0.6f),
            thresholdsSummary = p.getString(KEY_THRESHOLDS_SUMMARY, null),
            personalEqApplied = p.getBoolean(KEY_PERSONAL_EQ_APPLIED, false),
            hasRecording = recordingFile().exists(),
        )
    }

    fun refreshSystemVolume() {
        val audioManager =
            context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        _state.update {
            it.copy(
                systemVolumeRatio = max.takeIf { it > 0 }
                    ?.let { current.toFloat() / it } ?: 0f,
            )
        }
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    private fun message(text: String) = _state.update { it.copy(message = text) }

    // ------------------------------------------------------------ AI 分轨

    private fun songKey(song: Song): String = "${song.source.name}|${song.id}"

    private fun stemSongId(track: StemTrack): String? =
        stemReadyDir?.let {
            LOCAL_SONG_ID_PREFIX +
                Uri.fromFile(StemModelStore.stemFile(it, track)).toString()
        }

    /** 当前曲变化时判定分轨入口：本地/已下载给分离入口，在线如实说明先下载。 */
    private fun onSongChanged(song: Song?) {
        val key = song?.let { songKey(it) }
        val playingTrack = StemTrack.entries.firstOrNull { track ->
            song != null && song.id == stemSongId(track)
        }
        when {
            key == stemSongKey -> Unit
            playingTrack != null -> {
                stemSongKey = key
                _state.update {
                    it.copy(
                        stemChoice = StemPlaybackChoice.entries
                            .first { choice -> choice.track == playingTrack },
                    )
                }
            }
            song != null && stemOriginal?.let { songKey(it) } == key -> {
                stemSongKey = key
                _state.update {
                    it.copy(stemChoice = StemPlaybackChoice.ORIGINAL)
                }
            }
            else -> {
                stemSongKey = key
                stemOriginal = song
                stemSourceUri = null
                stemReadyDir = null
                _state.update {
                    it.copy(
                        stemKind = null,
                        stemReady = false,
                        stemChoice = StemPlaybackChoice.ORIGINAL,
                        stemError = null,
                    )
                }
                resolveStemEntry(song)
            }
        }
    }

    /** 模型刚下载完/回到本页时重查入口（模型就绪态与缓存命中都可能变）。 */
    fun refreshStemEntry() {
        val song = player.state.value.currentSong
        val original = stemOriginal
        when {
            song != null && original != null &&
                songKey(song) == songKey(original) -> resolveStemEntry(song)
            else -> {
                stemSongKey = null
                onSongChanged(song)
            }
        }
    }

    private fun resolveStemEntry(song: Song?) {
        stemResolveJob?.cancel()
        _state.update { it.copy(stemChecking = song != null) }
        stemResolveJob = song?.let { current ->
            viewModelScope.launch {
                val resolved = withContext(Dispatchers.IO) {
                    resolveStemSource(current)
                }
                resolved.takeIf {
                    stemOriginal?.let { songKey(it) } == songKey(current)
                }?.let { applied ->
                    stemSourceUri = applied.uri
                    stemReadyDir = applied.readyDir
                    _state.update {
                        it.copy(
                            stemKind = applied.kind,
                            stemChecking = false,
                            stemModelReady = applied.modelReady,
                            stemReady = applied.readyDir != null,
                            stemError = applied.note,
                        )
                    }
                }
            }
        }
    }

    private data class StemResolved(
        val kind: StemSourceKind?,
        val uri: Uri?,
        val readyDir: File?,
        val modelReady: Boolean,
        val note: String?,
    )

    private suspend fun resolveStemSource(song: Song): StemResolved {
        val tier = StemModelTier.FAST_SPLEETER_2STEM
        val modelReady = StemModelStore.isModelReady(context, tier)
        val localUri = song.localUriString()
        localUri?.takeIf { StemSeparation.isStemCacheUri(it) }?.let {
            return StemResolved(
                kind = null, uri = null, readyDir = null,
                modelReady = modelReady,
                note = "正在播放分轨文件；切回原曲后可管理分轨",
            )
        }
        val downloadedUri = localUri?.let { null } ?: downloadedUriFor(song)
        val kind = StemSeparation.classify(
            isLocalFile = localUri != null,
            hasDownloadedFile = downloadedUri != null,
        )
        val uri = (localUri ?: downloadedUri)?.let(Uri::parse)
        val readyDir = uri
            ?.takeIf { StemSeparation.eligible(kind) }
            ?.let { StemSeparator.lookupCached(context, it, tier)?.dir }
        return StemResolved(kind, uri, readyDir, modelReady, note = null)
    }

    /** 当前在线曲的已下载文件：同平台同 id、任务完成、文件还在才算。 */
    private fun downloadedUriFor(song: Song): String? {
        val infos = runCatching { downloads.downloadedFiles() }
            .getOrDefault(emptyList()).associateBy { it.taskId }
        return downloads.tasks.value
            .filter { task ->
                task.state == DownloadState.DONE &&
                    task.song.source == song.source &&
                    task.song.id == song.id
            }
            .firstNotNullOfOrNull { task ->
                infos[task.id]
                    ?.takeIf { it.exists }
                    ?.documentUri
            }
    }

    fun startStemSeparation() {
        val song = stemOriginal
        val uri = stemSourceUri
        val kind = _state.value.stemKind
        when {
            stemJob?.isActive == true -> return
            song == null -> message("先选一首歌，再分离")
            uri == null || kind == null || !StemSeparation.eligible(kind) ->
                message("在线歌曲先下载到本机，再回来分离")
            !_state.value.stemModelReady ->
                message("分轨模型未下载完整，先在上方下载模型")
            else -> {
                _state.update {
                    it.copy(
                        stemBusyPhase = StemPhase.HASHING,
                        stemProgress = 0f,
                        stemError = null,
                    )
                }
                stemJob = viewModelScope.launch {
                    runStemSeparation(song, uri, kind)
                }
            }
        }
    }

    private suspend fun runStemSeparation(
        song: Song,
        uri: Uri,
        kind: StemSourceKind,
    ) {
        try {
            val outcome = StemSeparator.separate(
                context = context,
                song = song,
                uri = uri,
                kind = kind,
                tier = StemModelTier.FAST_SPLEETER_2STEM,
                protectedDirNames =
                    setOfNotNull(stemReadyDir?.name),
            ) { phase, fraction ->
                _state.update {
                    it.copy(
                        stemBusyPhase = phase,
                        stemProgress =
                            StemSeparation.phaseProgress(phase, fraction),
                    )
                }
            }
            when (outcome) {
                is StemSeparator.Outcome.Success -> {
                    val stillCurrent =
                        stemOriginal?.let { songKey(it) } == songKey(song)
                    outcome.ready.dir.takeIf { stillCurrent }
                        ?.let { stemReadyDir = it }
                    _state.update {
                        it.copy(
                            stemBusyPhase = null,
                            stemProgress = 1f,
                            stemReady = it.stemReady || stillCurrent,
                        )
                    }
                    message(
                        "《${song.title}》双轨已在缓存，可直接切换人声/伴奏"
                            .takeIf { outcome.ready.fromCache }
                            ?: "《${song.title}》分离完成，可切换人声/伴奏",
                    )
                }
                is StemSeparator.Outcome.Failure -> _state.update {
                    it.copy(stemBusyPhase = null, stemError = outcome.message)
                }
            }
        } catch (e: CancellationException) {
            _state.update { it.copy(stemBusyPhase = null, stemProgress = 0f) }
            message("已取消分离")
        }
    }

    fun cancelStemSeparation() {
        stemJob?.cancel()
    }

    /** 原曲/人声/伴奏切换：复用现有播放器播本地分轨文件，保队列与进度。 */
    fun playStemChoice(choice: StemPlaybackChoice) {
        val original = stemOriginal ?: return
        val track = choice.track
        val target = when {
            track == null -> original
            stemReadyDir == null -> {
                message("双轨还没分离好，先分离这首歌")
                return
            }
            else -> original.copy(
                id = stemSongId(track) ?: return,
                title = StemSeparation.stemTitle(original.title, track),
            )
        }
        val playback = player.state.value
        val queue = playback.queue
        val index = playback.index
        val currentInQueue = queue.getOrNull(index)
        val replaceable = currentInQueue != null &&
            (songKey(currentInQueue) == songKey(original) ||
                StemTrack.entries.any { currentInQueue.id == stemSongId(it) })
        val newQueue = queue.takeIf { replaceable }
            ?.toMutableList()
            ?.apply { this[index] = target }
            ?: listOf(target)
        track?.takeIf {
            _state.value.accompanimentOn && !_state.value.karaokeOn
        }?.let { setAccompaniment(false) }
        stemReadyDir?.let { dir ->
            viewModelScope.launch(Dispatchers.IO) {
                StemModelStore.touch(dir)
            }
        }
        _state.update { it.copy(stemChoice = choice) }
        player.playAtPosition(target, newQueue, player.positionMs.value)
    }

    // ------------------------------------------------------------ 练歌

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

    /** 伴奏开关：开 = 人声消除档；关 = 恢复进入前的人声设置 */
    fun setAccompaniment(on: Boolean) {
        on.takeIf { it }?.let { _ ->
            audioEffectSettings.options().takeIf { it.vocalMode != 1 }
                ?.let { options ->
                    prefs.edit()
                        .putInt(KEY_PREV_VOCAL_MODE, options.vocalMode)
                        .putFloat(KEY_PREV_VOCAL_STRENGTH, options.vocalStrength)
                        .apply()
                }
            player.setVocal(1, _state.value.vocalStrength)
        } ?: player.setVocal(
            prefs.getInt(KEY_PREV_VOCAL_MODE, 0),
            prefs.getFloat(KEY_PREV_VOCAL_STRENGTH, 0.8f),
        )
    }

    fun setVocalStrength(strength: Float) {
        _state.update { it.copy(vocalStrength = strength) }
        _state.value.accompanimentOn.takeIf { it }
            ?.let { player.setVocal(1, strength) }
    }

    /** 进入 K歌前伴奏是否本来就开着（退出时据此决定是否恢复） */
    private var karaokePrevAccompaniment = false

    /** 一键 K歌：伴奏（人声消除）+ 大字歌词（界面）+ 录音打分一键组合进入。 */
    fun enterKaraoke() {
        _state.value.karaokeOn.takeIf { it }?.let { _ -> return }
        karaokePrevAccompaniment = _state.value.accompanimentOn
        setAccompaniment(true)
        _state.update { it.copy(karaokeOn = true) }
        when {
            _state.value.isRecording -> Unit
            hasMicPermission() -> startRecording()
            else -> message("K歌已开（伴奏+大字歌词）；授权麦克风后点「开始练歌」即可录音打分")
        }
    }

    /** 退出 K歌：停录音打分，恢复进入前的人声设置 */
    fun exitKaraoke() {
        _state.value.karaokeOn.takeUnless { it }?.let { _ -> return }
        _state.value.isRecording.takeIf { it }?.let { stopRecording() }
        karaokePrevAccompaniment.takeUnless { it }
            ?.let { setAccompaniment(false) }
        _state.update { it.copy(karaokeOn = false) }
        message("已退出 K歌，恢复进入前的人声设置")
    }

    fun toggleRecording() {
        _state.value.isRecording.takeIf { it }
            ?.let { stopRecording() } ?: startRecording()
    }

    private fun startRecording() {
        hasMicPermission().takeUnless { it }?.let { _ ->
            message("还没有麦克风权限，点「开始练歌」时授权后才能录音打分")
            return
        }
        stopRecordingPlayback()
        stopRequested = false
        _state.update {
            it.copy(
                isRecording = true,
                recordElapsedSeconds = 0f,
                currentNote = null,
                currentCentsOff = null,
                liveScore = null,
                scoreResult = null,
                curve = emptyList(),
            )
        }
        recordJob = viewModelScope.launch(Dispatchers.IO) {
            runRecording()
        }
    }

    private fun stopRecording() {
        stopRequested = true
    }

    /** 录音线程：AudioRecord 44.1k 单声道，2048 帧窗 / 1024 步进测音高，
     * 同步写 WAV（只留最近一次）。 */
    private suspend fun runRecording() {
        val sampleRate = 44_100
        val frameSize = 2048
        val hop = 1024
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
            withContext(Dispatchers.Main) {
                _state.update { it.copy(isRecording = false) }
                message("麦克风打开失败：${e.message ?: "未知错误"}")
            }
            return
        }
        (recorder.state != AudioRecord.STATE_INITIALIZED).takeIf { it }?.let { _ ->
            recorder.release()
            withContext(Dispatchers.Main) {
                _state.update { it.copy(isRecording = false) }
                message("麦克风初始化失败，可能被其他应用占用")
            }
            return
        }
        val file = recordingFile()
        file.parentFile?.mkdirs()
        val scorer = SingingScorer()
        var totalSamples = 0L
        var failure: String? = null
        try {
            RandomAccessFile(file, "rw").use { wav ->
                wav.setLength(0)
                wav.write(ByteArray(44)) // WAV 头占位，结束时回填
                try {
                    recorder.startRecording()
                    val frame = FloatArray(frameSize)
                    val hopBuffer = ShortArray(hop)
                    val writeBuffer = ByteArray(hop * 2)
                    var filled = 0
                    var hopCount = 0
                    while (!stopRequested &&
                        totalSamples < sampleRate.toLong() * MAX_RECORD_SECONDS
                    ) {
                        val read = recorder.read(hopBuffer, 0, hop)
                        if (read <= 0) {
                            failure = "录音读取出错（$read）"
                                .takeIf { read < 0 } ?: failure
                            break
                        }
                        for (i in 0 until read) {
                            val s = hopBuffer[i].toInt()
                            writeBuffer[i * 2] = (s and 0xFF).toByte()
                            writeBuffer[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                        }
                        wav.write(writeBuffer, 0, read * 2)
                        // 滑动窗：左移一个 hop，新采样补尾
                        System.arraycopy(frame, hop, frame, 0, frameSize - hop)
                        for (i in 0 until read) {
                            frame[frameSize - hop + i] = hopBuffer[i] / 32768f
                        }
                        filled += read
                        totalSamples += read
                        hopCount++
                        (filled >= frameSize).takeIf { it }?.let { _ ->
                            val atSeconds = totalSamples.toFloat() / sampleRate
                            val pitch = PitchDetection.detect(frame, sampleRate)
                            scorer.add(pitch, atSeconds)
                            (hopCount % 4 == 0).takeIf { it }?.let { _ ->
                                val result = hopCount.takeIf { it % 20 == 0 }
                                    ?.let { scorer.result() }
                                withContext(Dispatchers.Main) {
                                    _state.update {
                                        it.copy(
                                            recordElapsedSeconds = atSeconds,
                                            currentNote = pitch.noteName,
                                            currentCentsOff = pitch.centsOff,
                                            liveScore = result?.totalScore
                                                ?: it.liveScore,
                                            curve = result?.curve ?: it.curve,
                                        )
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    // 取消/异常也回填 WAV 头：占位 44 字节零头 + PCM
                    // 是播不了的坏文件，已录的部分不该陪葬
                    runCatching { recorder.stop() }
                    runCatching { writeWavHeader(wav, sampleRate, totalSamples * 2) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = "录音失败：${e.message ?: "未知错误"}"
        } finally {
            recorder.release()
        }
        val result = scorer.result()
        withContext(Dispatchers.Main) {
            _state.update {
                it.copy(
                    isRecording = false,
                    scoreResult = result,
                    liveScore = result.totalScore,
                    curve = result.curve,
                    hasRecording = file.exists() && file.length() > 44,
                )
            }
            failure?.let { message(it) }
        }
    }

    private fun writeWavHeader(
        wav: RandomAccessFile,
        sampleRate: Int,
        dataBytes: Long,
    ) {
        fun le32(v: Long) = byteArrayOf(
            (v and 0xFF).toByte(),
            ((v shr 8) and 0xFF).toByte(),
            ((v shr 16) and 0xFF).toByte(),
            ((v shr 24) and 0xFF).toByte(),
        )
        fun le16(v: Int) = byteArrayOf(
            (v and 0xFF).toByte(),
            ((v shr 8) and 0xFF).toByte(),
        )
        wav.seek(0)
        wav.writeBytes("RIFF")
        wav.write(le32(36 + dataBytes))
        wav.writeBytes("WAVEfmt ")
        wav.write(le32(16))
        wav.write(le16(1)) // PCM
        wav.write(le16(1)) // 单声道
        wav.write(le32(sampleRate.toLong()))
        wav.write(le32(sampleRate * 2L))
        wav.write(le16(2))
        wav.write(le16(16))
        wav.writeBytes("data")
        wav.write(le32(dataBytes))
    }

    private fun recordingFile(): File =
        File(File(context.cacheDir, "practice"), "last-practice.wav")

    fun toggleRecordingPlayback() {
        _state.value.isPlayingRecording.takeIf { it }?.let { _ ->
            stopRecordingPlayback()
            return
        }
        val file = recordingFile()
        file.exists().takeUnless { it }?.let { _ ->
            message("还没有录音，先练一次")
            return
        }
        // 回放录音时暂停伴奏，避免两路声音叠在一起
        player.state.value.isPlaying.takeIf { it }?.let { player.pause() }
        val mp = MediaPlayer()
        try {
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener { stopRecordingPlayback() }
            mp.prepare()
            mp.start()
            recordingPlayer = mp
            _state.update { it.copy(isPlayingRecording = true) }
        } catch (e: Exception) {
            // prepare/start 失败也要释放：MediaPlayer 占原生解码资源，
            // 只靠 GC 回收会让反复点回放把资源耗尽
            runCatching { mp.release() }
            message("录音回放失败：${e.message ?: "未知错误"}")
        }
    }

    private fun stopRecordingPlayback() {
        recordingPlayer?.let { mp ->
            runCatching { mp.stop() }
            mp.release()
        }
        recordingPlayer = null
        _state.update { it.copy(isPlayingRecording = false) }
    }

    // ------------------------------------------------------------ 现场模式

    fun setLiveVenue(venue: LiveMode.Venue?) {
        venue ?: run {
            restoreEffectSnapshot()
            prefs.edit().remove(KEY_LIVE_VENUE).apply()
            _state.update { it.copy(liveVenue = null) }
            message("现场模式已关，已恢复之前的混响/环绕设置")
            return
        }
        _state.value.liveVenue ?: saveEffectSnapshot()
        prefs.edit().putString(KEY_LIVE_VENUE, venue.name).apply()
        _state.update { it.copy(liveVenue = venue) }
        applyLiveRecipe(venue, _state.value.liveIntensity)
    }

    fun setLiveIntensity(intensity: Float, commit: Boolean) {
        _state.update { it.copy(liveIntensity = intensity) }
        commit.takeUnless { it }?.let { _ -> return }
        prefs.edit().putFloat(KEY_LIVE_INTENSITY, intensity).apply()
        _state.value.liveVenue?.let { applyLiveRecipe(it, intensity) }
    }

    private fun applyLiveRecipe(venue: LiveMode.Venue, intensity: Float) {
        val recipe = LiveMode.recipe(venue, intensity)
        player.setReverb(recipe.reverbPreset, recipe.reverbWet)
        player.setReverbMix(recipe.reverbDry, recipe.reverbWetGain)
        player.setSurround(
            recipe.surroundMode,
            recipe.surroundAmount,
            recipe.surroundSpeedHz,
        )
    }

    private fun saveEffectSnapshot() {
        val o = audioEffectSettings.options()
        prefs.edit()
            .putInt(KEY_SNAP_REVERB_PRESET, o.reverbPreset)
            .putFloat(KEY_SNAP_REVERB_WET, o.reverbWet)
            .putFloat(KEY_SNAP_REVERB_DRY, o.reverbDry)
            .putFloat(KEY_SNAP_REVERB_WET_GAIN, o.reverbWetGain)
            .putInt(KEY_SNAP_SURROUND_MODE, o.surroundMode)
            .putFloat(KEY_SNAP_SURROUND_AMOUNT, o.surroundAmount)
            .putFloat(KEY_SNAP_SURROUND_SPEED, o.surroundSpeedHz)
            .apply()
    }

    private fun restoreEffectSnapshot() {
        prefs.contains(KEY_SNAP_REVERB_PRESET).takeUnless { it }?.let { _ -> return }
        player.setReverb(
            prefs.getInt(KEY_SNAP_REVERB_PRESET, 0),
            prefs.getFloat(KEY_SNAP_REVERB_WET, 0.35f),
        )
        player.setReverbMix(
            prefs.getFloat(KEY_SNAP_REVERB_DRY, 1f),
            prefs.getFloat(KEY_SNAP_REVERB_WET_GAIN, 0.84f),
        )
        player.setSurround(
            prefs.getInt(KEY_SNAP_SURROUND_MODE, 0),
            prefs.getFloat(KEY_SNAP_SURROUND_AMOUNT, 0.35f),
            prefs.getFloat(KEY_SNAP_SURROUND_SPEED, 0.12f),
        )
    }

    // ------------------------------------------------------------ 听力保护

    fun setHearingCap(enabled: Boolean, capDb: Float) {
        player.setHearingCap(enabled, capDb)
        refreshSystemVolume()
    }

    // ------------------------------------------------------------ 听力测试

    fun startHearingTest() {
        player.state.value.isPlaying.takeIf { it }?.let {
            player.pause()
            message("已暂停音乐，安静环境下测更准；请戴好耳机")
        }
        hearingSession = HearingCare.HearingTestSession()
        _state.update {
            it.copy(
                hearingPhase = HearingPhase.IDLE,
                thresholdsSummary = null,
                hearingProgressDone = 0,
            )
        }
        playCurrentTone()
    }

    fun cancelHearingTest() {
        stopTone()
        hearingSession = null
        _state.update {
            it.copy(
                hearingPhase = HearingPhase.IDLE,
                hearingFrequencyHz = null,
            )
        }
    }

    fun answerHearing(heard: Boolean) {
        val session = hearingSession ?: return
        (_state.value.hearingPhase != HearingPhase.AWAITING_ANSWER).takeIf { it }?.let { _ -> return }
        session.answer(heard)
        session.isFinished.takeIf { it }
            ?.let { finishHearingTest(session) } ?: playCurrentTone()
    }

    private fun finishHearingTest(session: HearingCare.HearingTestSession) {
        val summary = HearingCare.thresholdsSummary(session.thresholds)
        val gains = HearingCare.personalEqGainsDb(session.thresholds)
        prefs.edit()
            .putString(KEY_THRESHOLDS_SUMMARY, summary)
            .putString(
                KEY_PERSONAL_EQ_GAINS,
                gains.joinToString(",") { it.toString() },
            )
            .apply()
        _state.update {
            it.copy(
                hearingPhase = HearingPhase.DONE,
                hearingFrequencyHz = null,
                hearingProgressDone = session.thresholds.size,
                thresholdsSummary = summary,
            )
        }
        val spread = HearingCare.thresholdSpreadDb(session.thresholds)
        message(
            "各频段阈值接近，个人 EQ 接近平坦（听力均衡）"
                .takeIf { spread < 10f }
                ?: "测试完成，可应用个人 EQ 补偿不敏感的频段",
        )
    }

    private fun playCurrentTone() {
        val session = hearingSession ?: return
        val freq = session.currentFrequencyHz ?: return
        val levelDb = session.currentLevelDb
        _state.update {
            it.copy(
                hearingPhase = HearingPhase.PLAYING_TONE,
                hearingFrequencyHz = freq,
                hearingLevelDb = levelDb,
                hearingProgressDone = session.progress.first,
                hearingProgressTotal = session.progress.second,
            )
        }
        viewModelScope.launch {
            playTone(freq, levelDb)
            (hearingSession === session &&
                _state.value.hearingPhase == HearingPhase.PLAYING_TONE).takeIf { it }?.let { _ ->
                _state.update { it.copy(hearingPhase = HearingPhase.AWAITING_ANSWER) }
            }
        }
    }

    /** 纯音 1.4s：增益走安全上限、首尾淡入淡出防咔哒声 */
    private suspend fun playTone(freqHz: Int, levelDb: Float) {
        stopTone()
        val sampleRate = 44_100
        val durationSeconds = 1.4f
        val frames = (sampleRate * durationSeconds).roundToInt()
        val gain = HearingCare.toneGain(levelDb)
        val samples = ShortArray(frames) { n ->
            val envelope = HearingCare.toneEnvelope(n.toFloat() / frames)
            val v = sin(2.0 * PI * freqHz * n / sampleRate) * gain * envelope
            (v * 32767).roundToInt().coerceIn(-32768, 32767).toShort()
        }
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
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(frames * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        } catch (e: Exception) {
            message("纯音播放失败：${e.message ?: "未知错误"}")
            return
        }
        toneTrack = track
        track.write(samples, 0, frames)
        track.play()
        delay((durationSeconds * 1000).toLong() + 100)
        stopTone()
    }

    private fun stopTone() {
        toneTrack?.let { track ->
            runCatching { track.stop() }
            track.release()
        }
        toneTrack = null
    }

    /** 应用个人 EQ：先快照当前 EQ，恢复时原样还回 */
    fun applyPersonalEq() {
        val gains = prefs.getString(KEY_PERSONAL_EQ_GAINS, null)
            ?.split(",")?.mapNotNull { it.toFloatOrNull() }
            ?.takeIf { it.size == 31 }
            ?: run {
                message("还没有听力测试结果，先完成一次测试")
                return
            }
        prefs.getBoolean(KEY_PERSONAL_EQ_APPLIED, false).takeUnless { it }?.let {
            val o = audioEffectSettings.options()
            prefs.edit()
                .putBoolean(KEY_SNAP_EQ_ENABLED, o.eqEnabled)
                .putString(
                    KEY_SNAP_EQ_GAINS,
                    o.eqGainsDb.joinToString(",") { it.toString() },
                )
                .putString(KEY_SNAP_EQ_PRESET, o.eqPresetName)
                .putString(KEY_SNAP_EQ_CUSTOM, o.eqCustomName)
                .apply()
        }
        player.setEq(
            enabled = true,
            gainsDb = gains.toFloatArray(),
            presetName = null,
            customName = "听力测试个人EQ",
        )
        prefs.edit().putBoolean(KEY_PERSONAL_EQ_APPLIED, true).apply()
        _state.update { it.copy(personalEqApplied = true) }
        message("个人 EQ 已应用（播放页 EQ 里可查看/微调）")
    }

    fun restorePreviousEq() {
        val gains = prefs.getString(KEY_SNAP_EQ_GAINS, null)
            ?.split(",")?.mapNotNull { it.toFloatOrNull() }
            ?.takeIf { it.size == 31 }
            ?: run {
                message("没有可恢复的 EQ 快照")
                return
            }
        player.setEq(
            enabled = prefs.getBoolean(KEY_SNAP_EQ_ENABLED, false),
            gainsDb = gains.toFloatArray(),
            presetName = prefs.getString(KEY_SNAP_EQ_PRESET, null),
            customName = prefs.getString(KEY_SNAP_EQ_CUSTOM, null),
        )
        prefs.edit().putBoolean(KEY_PERSONAL_EQ_APPLIED, false).apply()
        _state.update { it.copy(personalEqApplied = false) }
        message("已恢复应用个人 EQ 前的均衡设置")
    }

    override fun onCleared() {
        // 页面销毁时 K歌还没退出：恢复人声设置，别把伴奏留给日常播放
        (_state.value.karaokeOn && !karaokePrevAccompaniment).takeIf { it }?.let { _ ->
            runCatching { setAccompaniment(false) }
        }
        stopRequested = true
        recordJob?.cancel()
        stemResolveJob?.cancel()
        stopRecordingPlayback()
        stopTone()
        super.onCleared()
    }

    companion object {
        private const val PREFS = "practice_hearing"
        private const val MAX_RECORD_SECONDS = 600
        private const val KEY_PREV_VOCAL_MODE = "prev_vocal_mode"
        private const val KEY_PREV_VOCAL_STRENGTH = "prev_vocal_strength"
        private const val KEY_LIVE_VENUE = "live_venue"
        private const val KEY_LIVE_INTENSITY = "live_intensity"
        private const val KEY_SNAP_REVERB_PRESET = "snap_reverb_preset"
        private const val KEY_SNAP_REVERB_WET = "snap_reverb_wet"
        private const val KEY_SNAP_REVERB_DRY = "snap_reverb_dry"
        private const val KEY_SNAP_REVERB_WET_GAIN = "snap_reverb_wet_gain"
        private const val KEY_SNAP_SURROUND_MODE = "snap_surround_mode"
        private const val KEY_SNAP_SURROUND_AMOUNT = "snap_surround_amount"
        private const val KEY_SNAP_SURROUND_SPEED = "snap_surround_speed"
        private const val KEY_THRESHOLDS_SUMMARY = "thresholds_summary"
        private const val KEY_PERSONAL_EQ_GAINS = "personal_eq_gains"
        private const val KEY_PERSONAL_EQ_APPLIED = "personal_eq_applied"
        private const val KEY_SNAP_EQ_ENABLED = "snap_eq_enabled"
        private const val KEY_SNAP_EQ_GAINS = "snap_eq_gains"
        private const val KEY_SNAP_EQ_PRESET = "snap_eq_preset"
        private const val KEY_SNAP_EQ_CUSTOM = "snap_eq_custom"
    }
}

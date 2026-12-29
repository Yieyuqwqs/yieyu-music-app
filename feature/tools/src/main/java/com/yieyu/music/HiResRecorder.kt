package com.yieyu.music

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.LOCAL_SONG_ID_PREFIX
import com.yieyu.core.domain.util.FlacEncoder
import com.yieyu.core.domain.util.RecorderAudio
import com.yieyu.core.domain.util.RecordingFormat
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 一条录音文件（列表展示用；时长读文件头，读不出为 null 不编造） */
data class RecordingItem(
    val file: File,
    val format: RecordingFormat,
    val durationMs: Long?,
    val sizeBytes: Long,
    val modifiedAtMs: Long,
)

data class HiResRecorderState(
    val format: RecordingFormat = RecordingFormat.FLAC,
    val isRecording: Boolean = false,
    val isPaused: Boolean = false,
    val elapsedMs: Long = 0L,
    /** 当前电平（峰值/RMS dBFS）与峰值保持 */
    val level: RecorderAudio.Level = RecorderAudio.SILENCE,
    val peakHeldDb: Float = RecorderAudio.METER_FLOOR_DB,
    /** 实际采集声道（2=立体声 1=单声道，设备不支持立体声时如实降级） */
    val channels: Int = 2,
    val recordings: List<RecordingItem> = emptyList(),
    val message: String? = null,
)

/** 高清录音机：48kHz/16bit 无损采集，WAV（PCM 原样）/ FLAC（无损压缩）二选一，
 * 流式写盘内存恒定。 */
@HiltViewModel
class HiResRecorderViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val player: MusicPlayer,
) : ViewModel() {

    private val prefs = context.getSharedPreferences("hires_recorder", Context.MODE_PRIVATE)
    private val recordingsDir: File
        get() = File(context.filesDir, "recordings").apply { mkdirs() }

    private val _state = MutableStateFlow(
        HiResRecorderState(
            format = runCatching {
                RecordingFormat.valueOf(
                    prefs.getString(KEY_FORMAT, RecordingFormat.FLAC.name)
                        ?: RecordingFormat.FLAC.name,
                )
            }.getOrDefault(RecordingFormat.FLAC),
        ),
    )
    val state: StateFlow<HiResRecorderState> = _state.asStateFlow()

    @Volatile
    private var recordingThread: Thread? = null

    @Volatile
    private var stopRequested = false

    @Volatile
    private var pauseRequested = false

    /** 录音会话代次：旧线程的收尾只能动自己那一代的状态/字段 */
    @Volatile
    private var sessionGeneration = 0L

    @Volatile
    private var audioRecord: AudioRecord? = null

    init {
        refreshList()
    }

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

    fun setFormat(format: RecordingFormat) {
        _state.value.isRecording.takeIf { it }?.let { _ -> return }
        prefs.edit().putString(KEY_FORMAT, format.name).apply()
        _state.update { it.copy(format = format) }
    }

    fun startRecording() {
        _state.value.isRecording.takeIf { it }?.let { _ -> return }
        hasMicPermission().takeUnless { it }?.let { _ ->
            _state.update { it.copy(message = "没有麦克风权限，录不了") }
            return
        }
        // 录音时停掉音乐播放：外放会被麦克风收进去，也避免抢音频焦点打架
        player.pause()
        stopRequested = false
        pauseRequested = false
        val format = _state.value.format
        _state.update {
            it.copy(
                isRecording = true,
                isPaused = false,
                elapsedMs = 0L,
                level = RecorderAudio.SILENCE,
                peakHeldDb = RecorderAudio.METER_FLOOR_DB,
                message = null,
            )
        }
        val generation = ++sessionGeneration
        recordingThread = Thread(
            { recordLoop(format, generation) },
            "hires-recorder",
        ).apply { start() }
    }

    fun togglePause() {
        // 停止收尾中不许再暂停/继续：继续会把已停的 AudioRecord 重新拉起
        (!_state.value.isRecording || stopRequested).takeIf { it }?.let { _ -> return }
        pauseRequested = !pauseRequested
        val recorder = audioRecord
        runCatching {
            recorder?.let {
                pauseRequested.takeIf { paused -> paused }
                    ?.let { _ -> it.stop() } ?: it.startRecording()
            }
        }
        _state.update { it.copy(isPaused = pauseRequested) }
    }

    fun stopRecording() {
        _state.value.isRecording.takeUnless { it }?.let { _ -> return }
        stopRequested = true
        pauseRequested = false
        // 先停 AudioRecord 解开阻塞中的 read（同暂停路径），
        // 否则录音线程可能一直卡在 read 里退不出来
        runCatching { audioRecord?.stop() }
        val thread = recordingThread
        viewModelScope.launch {
            // 等线程真死才放行下一次录音：超时就清 isRecording 的话，
            // 新会话重置 stopRequested 后旧线程会跟着继续录——双录。收尾再慢也只是界面多停一会儿「录制中」，不拿双录换。
            withContext(Dispatchers.IO) { thread?.join() }
            recordingThread = recordingThread.takeUnless { it === thread }
            _state.update {
                it.copy(
                    isRecording = false,
                    isPaused = false,
                    level = RecorderAudio.SILENCE,
                    peakHeldDb = RecorderAudio.METER_FLOOR_DB,
                )
            }
            refreshList()
        }
    }

    /** 只有当前代次的录音线程能写界面状态，旧线程收尾不串台 */
    private fun updateSessionState(
        generation: Long,
        transform: (HiResRecorderState) -> HiResRecorderState,
    ) {
        generation.takeIf { it == sessionGeneration }
            ?.let { _state.update(transform) }
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    fun play(item: RecordingItem) {
        player.play(
            Song(
                id = LOCAL_SONG_ID_PREFIX +
                    android.net.Uri.fromFile(item.file).toString(),
                title = item.file.nameWithoutExtension,
                artist = "我的录音",
                durationMs = item.durationMs ?: 0L,
            ),
        )
    }

    fun delete(item: RecordingItem) {
        viewModelScope.launch(Dispatchers.IO) {
            val deleted = runCatching { item.file.delete() }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                _state.update {
                    it.copy(
                        message = "已删除 ${item.file.name}".takeIf { deleted }
                            ?: "删除失败：${item.file.name}",
                    )
                }
                refreshList()
            }
        }
    }

    fun refreshList() {
        viewModelScope.launch(Dispatchers.IO) {
            val items = recordingsDir.listFiles { file ->
                file.isFile &&
                    (file.extension.equals("wav", true) ||
                        file.extension.equals("flac", true))
            }?.map { file ->
                val format = RecordingFormat.FLAC
                    .takeIf { file.extension.equals("flac", true) }
                    ?: RecordingFormat.WAV
                RecordingItem(
                    file = file,
                    format = format,
                    durationMs = readDurationMs(file, format),
                    sizeBytes = file.length(),
                    modifiedAtMs = file.lastModified(),
                )
            }?.sortedByDescending { it.modifiedAtMs } ?: emptyList()
            _state.update { it.copy(recordings = items) }
        }
    }

    private fun readDurationMs(file: File, format: RecordingFormat): Long? =
        runCatching {
            val header = ByteArray(64)
            file.inputStream().use { input ->
                var read = 0
                var count = 0
                while (read < header.size &&
                    input.read(header, read, header.size - read)
                        .also { count = it } >= 0
                ) {
                    read += count
                }
            }
            when (format) {
                RecordingFormat.WAV ->
                    RecorderAudio.wavDurationMs(header, file.length())
                RecordingFormat.FLAC -> RecorderAudio.flacDurationMs(header)
            }
        }.getOrNull()

    /** 录音线程：AudioRecord 读 PCM16 → 电平表 → 写 WAV/FLAC。任何失败都停录并把原
     * 因写进 message，半成品文件删掉不冒充成品（录了超过 1 秒的保留并回填头——那是真录到的内容）。 */
    private fun recordLoop(format: RecordingFormat, generation: Long) {
        var recorder: AudioRecord? = null
        var outputFile: File? = null
        var framesWritten = 0L
        var channels = 2
        try {
            val created = createAudioRecord()
                ?: throw IllegalStateException(
                    "麦克风打不开：可能被其他 App 占用，或设备不支持 48kHz 采集",
                )
            recorder = created.first
            channels = created.second
            audioRecord = recorder
            updateSessionState(generation) { it.copy(channels = channels) }

            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(Date())
            val file = uniqueFile(
                RecorderAudio.recordingFileName(timestamp, format),
            )
            outputFile = file
            recorder.startRecording()

            val chunkFrames = RecorderAudio.SAMPLE_RATE / 10 // 100ms 一块
            val samples = ShortArray(chunkFrames * channels)
            file.outputStream().buffered().use { sink ->
                val flac = format.takeIf { it == RecordingFormat.FLAC }?.let {
                    FlacEncoder(sink, RecorderAudio.SAMPLE_RATE, channels)
                        .apply { writeHeader() }
                } ?: run {
                    sink.write(
                        RecorderAudio.wavHeader(
                            RecorderAudio.SAMPLE_RATE, channels, 0L,
                        ),
                    )
                    null
                }
                val wavBytes = ByteArray(samples.size * 2)
                // 代次被新会话取代（旧线程迟迟不退）时立刻收尾，不与新会话双录
                while (!stopRequested && generation == sessionGeneration) {
                    // 暂停等待（录音线程，非主线程）：暂停的那一轮只 park 不读，
                    // 与原 continue 口径一致（暂停中停止不会多读一次）
                    pauseRequested.takeIf { it }?.let { _ ->
                        java.util.concurrent.locks.LockSupport
                            .parkNanos(50_000_000L)
                    } ?: run {
                        val read = recorder.read(samples, 0, samples.size)
                        // 暂停/停止时 stop() 会让阻塞中的 read 返回错误码，不是真失败
                        (read < 0 && !pauseRequested && !stopRequested &&
                            generation == sessionGeneration).takeIf { it }?.let { _ ->
                            throw IllegalStateException("麦克风读取失败（错误码 $read）")
                        }
                        read.takeIf { it > 0 }?.let { read ->
                            val frames = read / channels
                            flac?.let { it.writeSamples(samples, frames) } ?: run {
                                var offset = 0
                                for (i in 0 until frames * channels) {
                                    val sample = samples[i]
                                    wavBytes[offset++] = sample.toByte()
                                    wavBytes[offset++] =
                                        (sample.toInt() ushr 8).toByte()
                                }
                                sink.write(wavBytes, 0, frames * channels * 2)
                            }
                            framesWritten += frames
                            val level = RecorderAudio.levelOf(samples, frames * channels)
                            updateSessionState(generation) { current ->
                                current.copy(
                                    elapsedMs = framesWritten * 1000L /
                                        RecorderAudio.SAMPLE_RATE,
                                    level = level,
                                    peakHeldDb = RecorderAudio.decayPeak(
                                        current.peakHeldDb, level.peakDb,
                                    ),
                                )
                            }
                        }
                    }
                }
                flac?.finish()
            }
            // 回填文件头（WAV 尺寸 / FLAC 总样本），列表时长才读得准
            patchHeader(file, format, framesWritten, channels)
            updateSessionState(generation) {
                it.copy(
                    message = "已保存 ${file.name}（" +
                        RecorderAudio.formatElapsed(
                            framesWritten * 1000L / RecorderAudio.SAMPLE_RATE,
                        ) + "）",
                )
            }
        } catch (e: Exception) {
            val file = outputFile
            file?.takeIf { framesWritten > RecorderAudio.SAMPLE_RATE }
                ?.let { kept ->
                    // 录了超过 1 秒才失败：保留已录内容并回填头，如实说明
                    runCatching {
                        patchHeader(kept, format, framesWritten, channels)
                    }
                    updateSessionState(generation) {
                        it.copy(
                            message = "录音中断（${e.message ?: "未知错误"}），" +
                                "已录部分保存在 ${kept.name}",
                        )
                    }
                } ?: run {
                    file?.delete()
                    updateSessionState(generation) {
                        it.copy(message = "录音失败：${e.message ?: "未知错误"}")
                    }
                }
        } finally {
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
            // 只清自己那台：新会话已接管字段时旧线程不能把它抹掉
            audioRecord = audioRecord.takeUnless { it === recorder }
            (!stopRequested && generation == sessionGeneration).takeIf { it }?.let { _ ->
                // 线程自己失败退出：同步状态，别让界面以为还在录
                _state.update {
                    it.copy(isRecording = false, isPaused = false)
                }
                refreshList()
            }
        }
    }

    /** 先立体声后单声道；都打不开返回 null */
    private fun createAudioRecord(): Pair<AudioRecord, Int>? =
        // 声道掩码表：下标 = channels - 1（1 单声道 / 2 立体声），先立体声后单声道
        listOf(2, 1).firstNotNullOfOrNull { channels ->
            val channelMask = listOf(
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.CHANNEL_IN_STEREO,
            )[channels - 1]
            val minBuffer = AudioRecord.getMinBufferSize(
                RecorderAudio.SAMPLE_RATE,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            minBuffer.takeIf { it > 0 }?.let { bufferSize ->
                val recorder = runCatching {
                    AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.MIC)
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(RecorderAudio.SAMPLE_RATE)
                                .setChannelMask(channelMask)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build(),
                        )
                        .setBufferSizeInBytes(bufferSize * 2)
                        .build()
                }.getOrNull()
                recorder?.takeIf { it.state == AudioRecord.STATE_INITIALIZED }
                    ?.let { it to channels }
                    .also { created ->
                        // 没建成的那台要释放，不能只靠 GC
                        created ?: recorder?.let { runCatching { it.release() } }
                    }
            }
        }

    private fun patchHeader(
        file: File,
        format: RecordingFormat,
        frames: Long,
        channels: Int,
    ) {
        RandomAccessFile(file, "rw").use { raf ->
            when (format) {
                RecordingFormat.WAV -> {
                    val dataBytes = frames * channels * 2
                    for ((offset, bytes) in RecorderAudio.wavSizePatches(dataBytes)) {
                        raf.seek(offset.toLong())
                        raf.write(bytes)
                    }
                }
                RecordingFormat.FLAC -> {
                    val packed = ByteArray(8)
                    raf.seek(FlacEncoder.TOTAL_SAMPLES_OFFSET.toLong())
                    raf.readFully(packed)
                    raf.seek(FlacEncoder.TOTAL_SAMPLES_OFFSET.toLong())
                    raf.write(FlacEncoder.patchPackedField(packed, frames))
                }
            }
        }
    }

    private fun uniqueFile(name: String): File {
        var candidate = File(recordingsDir, name)
        var suffix = 2
        while (candidate.exists()) {
            val base = name.substringBeforeLast('.')
            val extension = name.substringAfterLast('.')
            candidate = File(recordingsDir, "${base}_$suffix.$extension")
            suffix++
        }
        return candidate
    }

    override fun onCleared() {
        stopRequested = true
        pauseRequested = false
        runCatching { audioRecord?.stop() }
        super.onCleared()
    }

    private companion object {
        const val KEY_FORMAT = "format"
    }
}

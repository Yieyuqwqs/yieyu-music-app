package com.yieyu.music

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.repository.AudioEffectOptions
import com.yieyu.core.domain.repository.AudioEffectSettings
import com.yieyu.core.domain.util.IrLibrary
import com.yieyu.core.domain.util.RoomCorrection
import com.yieyu.core.player.IrLibraryStore
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「房间与空间音效」大板块的接线：房间声学修正（扫频测量 +
 * 多房间档案）与音乐厅卷积 IR 库（合成场馆 + 导入管理）。
 *
 * 共同原则（与项目铁律一致）：
 * - 测量无效如实报错并给具体引导，绝不生成假曲线；
 * - 手机麦克风未校准、合成 IR 是模型生成，界面如实标注近似/模型；
 * - 切换 IR/应用校正都走播放器既有音效链（卷积引擎 / 链尾
 *   独立 EQ31），参数进 AudioEffectOptions 持久化、重启恢复；
 * - 录音只在本机内存里分析，不落盘、不上传。
 */
@HiltViewModel
class RoomIrViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val player: MusicPlayer,
    private val audioEffectSettings: AudioEffectSettings,
) : ViewModel() {

    /** 一个已保存的房间档案（测量曲线 + 名字） */
    data class RoomProfile(
        val name: String,
        val correctionDb: List<Float>,
        val createdAtMs: Long,
    )

    data class UiState(
        // 房间校正当前状态（以音效偏好为准）
        val roomEqEnabled: Boolean = false,
        val roomEqProfileName: String? = null,
        val roomEqStrength: Float = 1f,
        val profiles: List<RoomProfile> = emptyList(),
        // 测量流程
        val measuring: Boolean = false,
        val measureProgress: Float = 0f,
        /** 测量成功待确认的结果（保存/应用前先让用户看指标） */
        val pendingCorrection: List<Float>? = null,
        val pendingMetrics: RoomCorrection.Metrics? = null,
        // IR 库
        val irSourceKind: Int = AudioEffectOptions.IR_SOURCE_BUILTIN,
        val irSynthId: String? = null,
        val irImportedId: String? = null,
        val imported: List<IrLibraryStore.ImportedIr> = emptyList(),
        val importing: Boolean = false,
        val message: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var measureJob: Job? = null

    @Volatile
    private var measureCancelled = false

    init {
        refresh()
    }

    fun refresh() {
        val options = audioEffectSettings.options()
        _state.update {
            it.copy(
                roomEqEnabled = options.roomEqEnabled,
                roomEqProfileName = options.roomEqProfileName,
                roomEqStrength = options.roomEqStrength,
                profiles = loadProfiles(),
                irSourceKind = options.irSourceKind,
                irSynthId = options.irSynthId,
                irImportedId = options.irImportedId,
                imported = IrLibraryStore.list(context),
            )
        }
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    private fun message(text: String) = _state.update { it.copy(message = text) }

    // ------------------------------------------------------------ 房间校正开关/强度

    fun setRoomEqEnabled(enabled: Boolean) {
        val options = audioEffectSettings.options()
        if (enabled && options.roomEqGainsDb.all { it == 0f }) {
            message("还没有测量曲线，先完成一次房间测量再开启")
            return
        }
        player.setRoomEq(
            enabled,
            options.roomEqProfileName,
            options.roomEqGainsDb,
            options.roomEqStrength,
        )
        refresh()
        message(if (enabled) "房间校正已开启" else "房间校正已关闭（撤销）")
    }

    /** 强度推子：拖动中只更新界面，松手（commit）才下发+落盘 */
    fun setRoomEqStrength(strength: Float, commit: Boolean) {
        val safe = if (strength.isFinite()) strength.coerceIn(0f, 1f) else 1f
        _state.update { it.copy(roomEqStrength = safe) }
        if (!commit) return
        val options = audioEffectSettings.options()
        player.setRoomEq(
            options.roomEqEnabled,
            options.roomEqProfileName,
            options.roomEqGainsDb,
            safe,
        )
        refresh()
    }

    // ------------------------------------------------------------ 扫频测量

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

    fun startMeasurement() {
        if (_state.value.measuring) return
        if (!hasMicPermission()) {
            message("还没有麦克风权限，授权后才能扫频测量")
            return
        }
        if (player.state.value.isPlaying) {
            player.pause()
            message("已暂停音乐；请把手机放在平时听音的位置，环境尽量安静")
        }
        measureCancelled = false
        _state.update {
            it.copy(
                measuring = true,
                measureProgress = 0f,
                pendingCorrection = null,
                pendingMetrics = null,
            )
        }
        measureJob = viewModelScope.launch(Dispatchers.IO) {
            val result = runMeasurement()
            withContext(Dispatchers.Main) {
                _state.update { it.copy(measuring = false, measureProgress = 0f) }
                when (result) {
                    is RoomCorrection.AnalysisResult.Success -> {
                        _state.update {
                            it.copy(
                                pendingCorrection = result.correctionDb,
                                pendingMetrics = result.metrics,
                            )
                        }
                        message(
                            "测量完成：信噪比 %.0f dB。确认后保存为房间档案并应用"
                                .format(result.metrics.snrDb),
                        )
                    }
                    is RoomCorrection.AnalysisResult.Failure ->
                        message(failureGuidance(result))
                    null -> message("测量已取消")
                }
            }
        }
    }

    fun cancelMeasurement() {
        measureCancelled = true
    }

    private fun failureGuidance(
        failure: RoomCorrection.AnalysisResult.Failure,
    ): String = when (failure.reason) {
        RoomCorrection.FailureReason.CLIPPED ->
            "测量无效：录音削波了（峰值 %.0f dBFS）。把音量调小一点、" +
                "手机离扬声器远一点再测".format(failure.metrics.peakDb)
        RoomCorrection.FailureReason.TOO_QUIET ->
            "测量无效：录到的扫频太安静（峰值 %.0f dBFS）。" +
                "确认扬声器在出声、音量开大些，麦克风别被遮挡"
                .format(failure.metrics.peakDb)
        RoomCorrection.FailureReason.LOW_SNR ->
            "测量无效：环境太吵（信噪比 %.0f dB，需要 ≥%.0f dB）。" +
                "关窗/关风扇、等安静时再测，或适当加大音量"
                .format(
                    failure.metrics.snrDb,
                    RoomCorrection.MIN_SNR_DB,
                )
        RoomCorrection.FailureReason.TOO_SHORT ->
            "测量无效：录音被打断了，请完整测完约 7 秒"
    }

    /**
     * 测量执行（IO 线程）：先开录音、再播扫频，录满协议长度
     * +0.3s 余量后反卷积分析。取消时返回 null。
     * 录音源优先 UNPROCESSED（绕过 AGC/降噪，频响不被处理链扭曲），
     * 设备不支持时回退 MIC——回退是真实能力边界，分析指标会如实体现。
     */
    private suspend fun runMeasurement(): RoomCorrection.AnalysisResult? {
        val spec = RoomCorrection.SweepSpec()
        val signal = RoomCorrection.generateMeasurementSignal(spec)
        val recordFrames = spec.totalFrames + spec.sampleRate * 3 / 10
        val recorded = FloatArray(recordFrames)

        val recorder = createRecorder(spec.sampleRate) ?: run {
            withContext(Dispatchers.Main) {
                message("麦克风打开失败，可能被其他应用占用")
            }
            return null
        }
        var track: AudioTrack? = null
        try {
            recorder.startRecording()
            // 录音先跑起来再出声，协议前段静音测到的是真实噪声底
            delay(150)
            track = createSweepTrack(spec.sampleRate, signal)
            track?.play()

            val chunk = ShortArray(2048)
            var filled = 0
            var lastProgressAt = 0
            while (filled < recordFrames && !measureCancelled) {
                val toRead = minOf(chunk.size, recordFrames - filled)
                val read = recorder.read(chunk, 0, toRead)
                if (read <= 0) break
                for (i in 0 until read) {
                    recorded[filled + i] = chunk[i] / 32768f
                }
                filled += read
                if (filled - lastProgressAt > spec.sampleRate / 4) {
                    lastProgressAt = filled
                    val progress = filled.toFloat() / recordFrames
                    withContext(Dispatchers.Main) {
                        _state.update { it.copy(measureProgress = progress) }
                    }
                }
            }
            if (measureCancelled) return null
            return RoomCorrection.analyze(
                recorded.copyOf(filled.coerceAtLeast(0)),
                spec,
            )
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                message("测量失败：${e.message ?: "未知错误"}")
            }
            return null
        } finally {
            runCatching { track?.stop() }
            track?.release()
            runCatching { recorder.stop() }
            recorder.release()
        }
    }

    private fun createRecorder(sampleRate: Int): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) return null
        for (source in listOf(
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.MIC,
        )) {
            val recorder = runCatching {
                AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build(),
                    )
                    .setBufferSizeInBytes(maxOf(minBuffer, 8192))
                    .build()
            }.getOrNull() ?: continue
            if (recorder.state == AudioRecord.STATE_INITIALIZED) {
                return recorder
            }
            recorder.release()
        }
        return null
    }

    private fun createSweepTrack(
        sampleRate: Int,
        signal: FloatArray,
    ): AudioTrack? {
        val samples = ShortArray(signal.size) { index ->
            (signal[index] * 32767f).roundToInt()
                .coerceIn(-32768, 32767).toShort()
        }
        val track = runCatching {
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
                .setBufferSizeInBytes(samples.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        }.getOrNull() ?: return null
        track.write(samples, 0, samples.size)
        return track
    }

    // ------------------------------------------------------------ 房间档案

    /** 保存待确认曲线为档案并立即应用 */
    fun savePendingAsProfile(name: String) {
        val correction = _state.value.pendingCorrection ?: return
        val safeName = name.replace('\t', ' ').replace('\n', ' ')
            .trim().ifBlank { "房间 ${_state.value.profiles.size + 1}" }
            .take(32)
        val profiles = loadProfiles().filterNot { it.name == safeName }
        if (profiles.size >= MAX_PROFILES) {
            message("房间档案已满（最多 $MAX_PROFILES 个），先删一个旧的")
            return
        }
        saveProfiles(
            profiles + RoomProfile(
                safeName, correction, System.currentTimeMillis(),
            ),
        )
        _state.update {
            it.copy(pendingCorrection = null, pendingMetrics = null)
        }
        applyProfile(safeName, correction)
    }

    fun discardPending() {
        _state.update {
            it.copy(pendingCorrection = null, pendingMetrics = null)
        }
        message("已丢弃这次测量结果，未改动当前校正")
    }

    fun applyProfile(profile: RoomProfile) =
        applyProfile(profile.name, profile.correctionDb)

    private fun applyProfile(name: String, correctionDb: List<Float>) {
        val options = audioEffectSettings.options()
        player.setRoomEq(true, name, correctionDb, options.roomEqStrength)
        refresh()
        message("已应用房间档案「$name」")
    }

    fun deleteProfile(profile: RoomProfile) {
        saveProfiles(loadProfiles().filterNot { it.name == profile.name })
        // 删的是当前应用的档案：曲线仍在音效偏好里响着，只摘名字标识，
        // 不擅自关掉用户正在听的校正（撤销走上面的开关）
        val options = audioEffectSettings.options()
        if (options.roomEqProfileName == profile.name) {
            player.setRoomEq(
                options.roomEqEnabled,
                null,
                options.roomEqGainsDb,
                options.roomEqStrength,
            )
        }
        refresh()
        message("已删除房间档案「${profile.name}」")
    }

    private fun loadProfiles(): List<RoomProfile> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PROFILES, null) ?: return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 3) return@mapNotNull null
            val gains = parts[1].split(',').mapNotNull { it.toFloatOrNull() }
            if (gains.size != RoomCorrection.BAND_COUNT) {
                return@mapNotNull null
            }
            RoomProfile(
                name = parts[0],
                correctionDb = gains,
                createdAtMs = parts[2].toLongOrNull() ?: 0L,
            )
        }.toList()
    }

    private fun saveProfiles(profiles: List<RoomProfile>) {
        val raw = profiles.joinToString("\n") { profile ->
            listOf(
                profile.name,
                profile.correctionDb.joinToString(","),
                profile.createdAtMs.toString(),
            ).joinToString("\t")
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_PROFILES, raw).apply()
    }

    // ------------------------------------------------------------ IR 库

    fun selectSynthVenue(venue: IrLibrary.SynthVenue) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = player.setCustomIr(
                AudioEffectOptions.IR_SOURCE_SYNTH, venue.id, null,
            )
            withContext(Dispatchers.Main) {
                refresh()
                message(
                    if (ok) {
                        "已切换到合成场馆「${venue.label}」（模型生成，非实测采样）"
                    } else {
                        "切换失败：场馆 IR 生成不了，当前混响保持不变"
                    },
                )
            }
        }
    }

    fun selectImported(entry: IrLibraryStore.ImportedIr) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = player.setCustomIr(
                AudioEffectOptions.IR_SOURCE_IMPORTED, null, entry.id,
            )
            withContext(Dispatchers.Main) {
                refresh()
                message(
                    if (ok) {
                        "已切换到导入 IR「${entry.name}」"
                    } else {
                        "切换失败：IR 文件读不到，当前混响保持不变"
                    },
                )
            }
        }
    }

    /** 切回内置房间（选上次的内置房间号；没有就关混响） */
    fun selectBuiltin() {
        val options = audioEffectSettings.options()
        val preset = if (options.irSourceKind ==
            AudioEffectOptions.IR_SOURCE_BUILTIN
        ) {
            options.reverbPreset
        } else {
            // 自定义 IR 的载体是 3（大厅），切回即真用大厅内置 IR
            3
        }
        player.setReverb(preset, options.reverbWet)
        refresh()
        message("已切回内置混响房间")
    }

    fun importIr(displayName: String, bytes: ByteArray) {
        if (_state.value.importing) return
        _state.update { it.copy(importing = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = IrLibraryStore.import(context, displayName, bytes)
            withContext(Dispatchers.Main) {
                _state.update { it.copy(importing = false) }
                refresh()
                message(
                    when (outcome) {
                        is IrLibraryStore.ImportOutcome.Success ->
                            "已导入 IR「${outcome.entry.name}」" +
                                "（%.1f 秒，峰值已归一化到 -1dBFS），点它即可试听"
                                    .format(outcome.entry.durationSeconds)
                        is IrLibraryStore.ImportOutcome.Invalid ->
                            importErrorGuidance(outcome.error)
                        IrLibraryStore.ImportOutcome.LibraryFull ->
                            "导入 IR 已满（最多 ${IrLibraryStore.MAX_IMPORTED} 个），先删一个旧的"
                        IrLibraryStore.ImportOutcome.IoFailure ->
                            "导入失败：文件写不进去（存储不可用）"
                    },
                )
            }
        }
    }

    private fun importErrorGuidance(error: IrLibrary.ImportError): String =
        when (error) {
            IrLibrary.ImportError.TOO_LARGE ->
                "导入失败：文件超过 16MB，IR 不需要这么大"
            IrLibrary.ImportError.NOT_WAV ->
                "导入失败：不是有效的 WAV 文件（只支持 WAV 脉冲响应）"
            IrLibrary.ImportError.UNSUPPORTED_FORMAT ->
                "导入失败：WAV 格式不支持（需 PCM 8/16/24/32 位或 float32，" +
                    "采样率 8k..192k）"
            IrLibrary.ImportError.UNSUPPORTED_CHANNELS ->
                "导入失败：声道数不支持（卷积只收单声道/立体声/四声道真立体声）"
            IrLibrary.ImportError.TOO_LONG ->
                "导入失败：IR 超过 4 秒上限（卷积内核上限），请先裁剪"
            IrLibrary.ImportError.TOO_SHORT ->
                "导入失败：文件太短（不足 0.05 秒），不像脉冲响应"
            IrLibrary.ImportError.SILENT ->
                "导入失败：文件近乎静音（峰值低于 -50dBFS），放大它只会放大噪声"
        }

    fun deleteImported(entry: IrLibraryStore.ImportedIr) {
        val options = audioEffectSettings.options()
        val inUse = options.irSourceKind ==
            AudioEffectOptions.IR_SOURCE_IMPORTED &&
            options.irImportedId == entry.id
        if (inUse) {
            // 正在用的先切回内置，再删文件，避免播放链指向已删 IR
            selectBuiltin()
        }
        IrLibraryStore.delete(context, entry.id)
        refresh()
        message("已删除导入 IR「${entry.name}」")
    }

    companion object {
        const val MAX_PROFILES = 12
        private const val PREFS = "room_profiles"
        private const val KEY_PROFILES = "profiles"
    }
}

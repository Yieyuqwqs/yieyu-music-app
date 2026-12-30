package com.yieyu.core.player

import com.yieyu.core.domain.util.asBit
import com.yieyu.core.domain.util.finiteOrNull
import com.yieyu.core.domain.util.finiteOr
import com.yieyu.core.domain.util.finiteCoerceIn
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.core.content.FileProvider
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.MonoMode
import com.yieyu.core.domain.model.PodcastLogic
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongAudioFeatures
import com.yieyu.core.domain.repository.ArtworkSource
import com.yieyu.core.domain.repository.AudioEffectOptions
import com.yieyu.core.domain.repository.AudioEffectSettings
import com.yieyu.core.domain.repository.AudioFocusBehavior
import com.yieyu.core.domain.model.DataCategory
import com.yieyu.core.domain.model.HeadTrackingLogic
import com.yieyu.core.domain.model.PersonalHrtfProfile
import com.yieyu.core.domain.model.YawSmoother
import com.yieyu.core.domain.model.DataUsageLogic
import com.yieyu.core.domain.repository.CarLyricMode
import com.yieyu.core.domain.repository.DataUsageRepository
import com.yieyu.core.domain.repository.PlaybackOptions
import com.yieyu.core.domain.repository.PlaybackSettings
import com.yieyu.core.domain.repository.ResolveAttempt
import com.yieyu.core.domain.repository.isLocalFile
import com.yieyu.core.domain.repository.localUriString
import com.yieyu.core.nativebridge.NativeAudioBridge
import com.yieyu.core.nativebridge.SpectrumAudioProcessor
import com.yieyu.core.player.artwork.ArtworkCache
import com.yieyu.core.player.audio.BitPerfectLogic
import com.yieyu.core.player.audio.ChannelBalanceProcessor
import com.yieyu.core.player.audio.DsdExtractorsFactory
import com.yieyu.core.player.audio.DsdStreamInfo
import com.yieyu.core.player.audio.OutputFormat
import com.yieyu.core.player.audio.OutputFormatProbe
import com.yieyu.core.player.audio.UsbDacCapability
import com.yieyu.core.player.audio.UsbDacMonitor
import com.yieyu.core.player.audio.HeadTracker
import com.yieyu.core.player.audio.ReverseRenderer
import com.yieyu.core.player.audio.HiresAudioProcessor
import com.yieyu.core.player.audio.PersonalHrtfProcessor
import com.yieyu.core.player.audio.SpatialPlacementProcessor
import com.yieyu.core.player.settings.SpatialPlacementState
import com.yieyu.core.player.settings.SpatialPlacementStore
import com.yieyu.core.player.audio.HeaderAwareDataSources
import com.yieyu.core.nativebridge.NativeExpander
import com.yieyu.core.nativebridge.NativeLoudness
import com.yieyu.core.nativebridge.NativeMultiband
import com.yieyu.core.domain.util.IrLibrary
import com.yieyu.core.domain.util.LogRedactor
import com.yieyu.core.player.audio.SpectrumRenderersFactory
import com.yieyu.core.player.audio.VocoderAudioProcessor
import com.yieyu.core.player.audio.YieyuAudioProcessorChain
import com.yieyu.core.player.data.PlaybackSnapshot
import com.yieyu.core.player.data.PodcastStore
import com.yieyu.core.domain.codec.PlaybackRestore
import com.yieyu.core.player.data.PlaybackStore
import com.yieyu.core.player.data.TempoKeyCache
import com.yieyu.core.player.playback.AudioInterruptionController
import com.yieyu.core.player.playback.PlaybackFeatureMath
import com.yieyu.core.player.playback.PrefetchPolicy
import com.yieyu.core.player.playback.DefinitiveResolveFailure
import com.yieyu.core.player.playback.UrlResolver
import com.yieyu.core.player.service.PlaybackServiceStarter
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

/**
 * AudioChain：播放核心协作类（架构第五批拆器官）。
 * 函数体自 ExoMusicPlayer 逐字搬家，状态仍由门面持有（单一源头），
 * 本类只经 [host] 读门面状态、调门面委托，不与其它协作类直连。
 * 线程：与门面同（ExoPlayer 主线程；取链/探测在函数内既有 IO 协程）。
 */
internal class AudioChain(private val host: ExoMusicPlayer) {

    suspend fun audioFeaturesSnapshot(): Map<String, SongAudioFeatures> = with(host) {
            // 冷启动后用户直接进情绪电台时缓存可能还没 load 完：先确保读盘，
            // 免得把「还没读完」误报成「没有分析数据」
            tempoKeyCache.takeUnless { it.loaded }?.load()
            return tempoKeyCache.snapshot()
    }

    /** 传感器偏航（传感器线程）：平滑防抖 + 节流下发声场链 */
    internal fun onHeadYaw(sensorYawDegrees: Float) : Unit = with(host) {
            val now = SystemClock.elapsedRealtimeNanos()
            val dtMs = lastHeadPoseNanos.takeIf { it != 0L }
                ?.let { (now - it) / 1_000_000f } ?: 20f
            lastHeadPoseNanos = now
            // 低通平滑防抖；传感器采样已节流 50Hz，这里再节流声场下发到 50Hz 上限
            smoothedHeadYawRad = headYawSmoother.update(
                HeadTrackingLogic.headYawRadFromSensorYawDegrees(sensorYawDegrees),
                dtMs,
            )
            val degrees = Math.toDegrees(smoothedHeadYawRad.toDouble()).toFloat()
            degrees.takeIf {
                kotlin.math.abs(it - _headYawDegrees.value) >= 0.5f
            }?.let { _headYawDegrees.value = it }
            now.takeIf { it - lastSpatialApplyNanos >= 20_000_000L }
                ?.let {
                    lastSpatialApplyNanos = it
                    applySpatialChain()
                }
    }

    internal fun applyVolume() : Unit = with(host) {
            // 直通时软件音量必须钉在 1.0：淡化/压低/闹钟渐强都是样本缩放，
            // 会毁 bit-perfect 与 DoP 标记。音量交给系统媒体音量/DAC 硬件音量。
            exoPlayer.volume = bitPerfectActive.takeIf { it }?.let { 1f }
                ?: (envelopeVolume * duckFactor * alarmFadeFactor)
                    .coerceIn(0f, 1f)
    }

    fun setAlarmFadeFactor(factor: Float) : Unit = with(host) {
            alive() ?: return
            alarmFadeFactor = factor.finiteCoerceIn(0f, 1f, 1f)
            applyVolume()
    }

    internal fun setEnvelopeVolume(value: Float) : Unit = with(host) {
            envelopeVolume = value.coerceIn(0f, 1f)
            applyVolume()
    }

    /** 频谱 + 节拍脉冲拉取（20fps）：暂停或没人看（无订阅者：后台/不在播放页）
     * 时不空转 FFT，脉冲归零画面静止。BPM 累积在 native 抽头里，不受门控影响 */
    internal suspend fun spectrumTicker() : Unit = with(host) {
            val bins = FloatArray(NativeAudioBridge.BIN_COUNT)
            while (true) {
                val watched = _spectrum.subscriptionCount.value > 0 ||
                    _beatPulse.subscriptionCount.value > 0
                (_state.value.isPlaying && watched).takeIf { it }?.let {
                    spectrumProcessor.analyze(bins).takeIf { count -> count > 0 }
                        ?.let { _spectrum.value = bins.copyOf() }
                    // 节拍脉冲同节拍取（轻量通路，不跑自相关）；变化太小不发，
                    // 免得叶子节点无谓重组
                    spectrumProcessor.beatPulse().takeIf { pulse ->
                        kotlin.math.abs(pulse - _beatPulse.value) > 0.01f
                    }?.let { pulse -> _beatPulse.value = pulse }
                    delay(50)
                } ?: run {
                    _beatPulse.takeIf { it.value != 0f }
                        ?.let { it.value = 0f }
                    delay(500)
                }
            }
    }

    fun setEq(
        enabled: Boolean,
        gainsDb: FloatArray,
        presetName: String?,
        customName: String?,
        persist: Boolean,
    ) : Unit = with(host) {
            alive() ?: return
            // EQ 挂在音频抽头的 C 会话上，所以这里只是把参数下发
            val safeGains = gainsDb.map { it.finiteOr(0f) }.toFloatArray()
            spectrumProcessor.setEq(enabled, safeGains)
            // 拖动绘制时每秒几十次下发：只进引擎，落盘等松手 commit，避免写盘抖动
            persist.takeIf { it } ?: return
            persistEffectOptions {
                it.copy(
                    eqEnabled = enabled,
                    eqGainsDb = safeGains.toList(),
                    eqPresetName = presetName,
                    eqCustomName = customName,
                )
            }
    }

    fun setSurround(mode: Int, amount: Float, speedHz: Float) : Unit = with(host) {
            alive() ?: return
            val safeMode = mode.coerceIn(0, 3)
            val safeAmount = amount.finiteCoerceIn(0f, 1f, 0f)
            val safeSpeed = speedHz.finiteOrNull()?.coerceAtLeast(0f) ?: 0f
            spectrumProcessor.setSurround(safeMode, safeAmount, safeSpeed)
            persistEffectOptions {
                it.copy(
                    surroundMode = safeMode,
                    surroundAmount = safeAmount,
                    surroundSpeedHz = safeSpeed,
                )
            }
    }

    fun setReverbMix(dry: Float, wetGain: Float) : Unit = with(host) {
            alive() ?: return
            val safeDry = dry.finiteCoerceIn(0f, 2f, 1f)
            val safeWetGain = wetGain.finiteCoerceIn(0f, 2.4f, 0f)
            spectrumProcessor.setReverbMix(safeDry, safeWetGain)
            persistEffectOptions { it.copy(reverbDry = safeDry, reverbWetGain = safeWetGain) }
    }

    fun setReverb(preset: Int, wet: Float, irWav: ByteArray?) : Unit = with(host) {
            alive() ?: return
            // 选内置房间 = 切回内置 IR 来源（合成/导入 IR 让位）。IR 在这里读：换房间就该由播放链路负责装载，
            // 不该依赖界面层先读到。
            val irKey = preset.takeIf { it > 0 }?.let { "builtin:$it" } ?: "off"
            val needIr = irKey != lastIrKey
            val wav = when {
                irWav != null -> irWav
                needIr -> ReverbIr.read(appContext, preset)
                else -> null
            }
            Unit.takeIf { needIr || preset <= 0 }?.let {
                irLoaded = wav != null
                lastIrKey = irKey
            }
            spectrumProcessor.setReverb(preset, wet, wav)
            persistEffectOptions {
                it.copy(
                    reverbPreset = preset.coerceIn(0, AudioEffectOptions.MAX_REVERB_PRESET),
                    reverbWet = wet.finiteCoerceIn(0f, 1f, it.reverbWet),
                    irSourceKind = AudioEffectOptions.IR_SOURCE_BUILTIN,
                )
            }
            updateState {
                it.copy(
                    irSourceKind = AudioEffectOptions.IR_SOURCE_BUILTIN,
                    irLabel = null,
                )
            }
            /* 换房间时把「这间房校准好的干湿量」一起套上（老项目的 mainGain / sendGain）。顺序必须在
             * setReverb 之后：setReverb 会按推子值重算 wetGain，会覆盖掉。 */
            needIr.takeIf { it }?.let {
                ReverbIr.room(preset)?.let { room ->
                    spectrumProcessor.setReverbMix(room.dry, room.wet)
                    persistEffectOptions { it.copy(reverbDry = room.dry, reverbWetGain = room.wet) }
                }
            }
    }

    /** 只调效果量不换 IR：合成/导入 IR 激活时播放页推子走这里。 */
    fun setReverbWet(wet: Float) : Unit = with(host) {
            alive() ?: return
            val safeWet = wet.finiteOrNull()?.coerceIn(0f, 1f) ?: return
            spectrumProcessor.setReverb(effectOptions.reverbPreset, safeWet)
            persistEffectOptions { it.copy(reverbWet = safeWet) }
    }

    /** 切换到合成场馆 / 导入 IR（IR 库试听）。 */
    fun setCustomIr(
        kind: Int,
        synthId: String?,
        importedId: String?,
    ): Boolean = with(host) {
            alive() ?: return false
            val source = resolveCustomIr(kind, synthId, importedId) ?: return false
            val carrierPreset = ExoMusicPlayer.CUSTOM_IR_CARRIER_PRESET
            val wet = (source.wetGain / 2.4f).coerceIn(0f, 1f)
            spectrumProcessor.setReverb(carrierPreset, wet, source.wav)
            spectrumProcessor.setReverbMix(source.dry, source.wetGain)
            irLoaded = true
            lastIrKey = source.irKey
            persistEffectOptions {
                it.copy(
                    reverbPreset = carrierPreset,
                    reverbWet = wet,
                    reverbDry = source.dry,
                    reverbWetGain = source.wetGain,
                    irSourceKind = kind,
                    // 只更新本次来源对应的身份字段，另一来源的记录保留
                    irSynthId = listOf(it.irSynthId, synthId)[
                        (kind == AudioEffectOptions.IR_SOURCE_SYNTH).asBit()
                    ],
                    irImportedId = listOf(it.irImportedId, importedId)[
                        (kind == AudioEffectOptions.IR_SOURCE_IMPORTED).asBit()
                    ],
                    irImportedName = source.label.takeIf {
                        kind == AudioEffectOptions.IR_SOURCE_IMPORTED
                    } ?: it.irImportedName,
                )
            }
            updateState { it.copy(irSourceKind = kind, irLabel = source.label) }
            return true
    }

    /** 按来源解析自定义 IR；解析不到返回 null，当前混响原样保留 */
    internal fun resolveCustomIr(
        kind: Int,
        synthId: String?,
        importedId: String?,
    ): ExoMusicPlayer.CustomIrSource? = with(host) {
        when (kind) {
            AudioEffectOptions.IR_SOURCE_SYNTH -> {
                val venue = IrLibrary.venue(synthId) ?: return null
                ExoMusicPlayer.CustomIrSource(
                    wav = IrLibrary.synthWavBytes(venue),
                    label = venue.label,
                    dry = venue.dry,
                    wetGain = venue.wetGain,
                    irKey = "synth:$synthId",
                )
            }
            AudioEffectOptions.IR_SOURCE_IMPORTED -> {
                val entry = IrLibraryStore.entry(appContext, importedId) ?: return null
                val wav = IrLibraryStore.read(appContext, importedId) ?: return null
                ExoMusicPlayer.CustomIrSource(
                    wav = wav,
                    label = entry.name,
                    dry = 1.0f,
                    wetGain = 0.9f,
                    irKey = "imported:$importedId",
                )
            }
            else -> null
        }
    }

    /** IR 来源显示名（合成取场馆名、导入取存的名字、内置为 null） */
    internal fun irLabelOf(options: AudioEffectOptions): String? = with(host) {
            when (options.irSourceKind) {
                AudioEffectOptions.IR_SOURCE_SYNTH ->
                    IrLibrary.venue(options.irSynthId)?.label
                AudioEffectOptions.IR_SOURCE_IMPORTED -> options.irImportedName
                else -> null
            }
    }

    fun setHiresTarget(targetRate: Int) : Unit = with(host) {
            alive() ?: return
            // 只认约定的两档，任意正值（如 500k）会让 sink 打开失败
            val next = when (targetRate) { 96_000, 192_000 -> targetRate else -> 0 }
            persistEffectOptions { it.copy(hiresTarget = next) }
            // 直通期间升频被旁路钉在 0：只记意图，退出直通时 applyBitPerfect 恢复
            bitPerfectActive.takeUnless { it } ?: return
            next.takeUnless { it == hiresProcessor.targetRate } ?: return
            hiresProcessor.targetRate = next
            alive()?.let {
                // 触发一次管道重建：seek 到当前位置，AudioSink 会重新 configure
                exoPlayer.seekTo(exoPlayer.currentPosition.coerceAtLeast(0L))
            }
    }

    fun setUsbBitPerfect(enabled: Boolean) : Unit = with(host) {
            alive() ?: return
            persistEffectOptions { it.copy(usbBitPerfectEnabled = enabled) }
            applyBitPerfect(rebuildPipeline = true)
    }

    fun setDopEnabled(enabled: Boolean) : Unit = with(host) {
            alive() ?: return
            persistEffectOptions { it.copy(dopEnabled = enabled) }
            refreshBitPerfectState()
            // 当前曲是 DSD 时格式（PCM/DoP 载波）要重建才切换；非 DSD 下一首自然生效
            Unit.takeIf {
                currentSongIsDsd() && !queuePending &&
                    exoPlayer.mediaItemCount > 0
            }?.let { rebuildCurrent() }
    }

    /** DAC 插拔/能力变化：更新设备并重新判定；生效状态翻转时重建管道 */
    internal fun onUsbDacChanged(
        capability: UsbDacCapability?,
        info: AudioDeviceInfo?,
    ) : Unit = with(host) {
            usbDac = capability
            usbDacInfo = info
            alive()?.let { applyBitPerfect(rebuildPipeline = true) }
    }

    internal fun applyBitPerfect(rebuildPipeline: Boolean) : Unit = with(host) {
            val active = effectOptions.usbBitPerfectEnabled && usbDac != null
            val wasActive = bitPerfectActive
            bitPerfectActive = active
            spectrumProcessor.bypassEffects = active
            spatialProcessor.bypass = active
            personalHrtfProcessor.bypass = active
            balanceProcessor.bypass = active
            processorChain.setBypass(active)
            hiresProcessor.targetRate = listOf(effectOptions.hiresTarget, 0)[active.asBit()]
            runCatching {
                exoPlayer.setPreferredAudioDevice(usbDacInfo.takeIf { active })
            }
            active.takeIf { it }?.let {
                // 淡化包络清零：退出直通时不残留半路音量
                fadeInJob?.cancel()
                envelopeVolume = 1f
            }
            applyGainChain()
            applyVolume()
            refreshBitPerfectState()
            Unit.takeIf {
                rebuildPipeline && wasActive != active && !isReleased &&
                    !queuePending && exoPlayer.mediaItemCount > 0
            } ?: return
            Unit.takeIf { effectOptions.dopEnabled && currentSongIsDsd() }
                ?.let {
                    // DSD 格式可能在 PCM/DoP 间切换，必须重建源（seek 不换 Extractor 格式）
                    rebuildCurrent()
                } ?: exoPlayer.seekTo(
                // seek 到当前位置触发管道重建：旁路处理器的 configure(NOT_SET) 才生效
                exoPlayer.currentPosition.coerceAtLeast(0L),
            )
    }

    internal fun currentSongIsDsd(): Boolean = with(host) {
            val song = _state.value.currentSong ?: return false
            return lastDsdSongKey == keyOf(song)
    }

    internal fun decideDop(info: DsdStreamInfo): Boolean = with(host) {
            lastDsdInfo = info
            lastDsdSongKey = _state.value.currentSong?.let { keyOf(it) }
            refreshBitPerfectState()
            effectOptions.dopEnabled.takeIf { it } ?: return false
            return BitPerfectLogic.dopAvailability(
                bitPerfectActive = bitPerfectActive,
                device = usbDac,
                carrierRate = info.dopCarrierRate,
                sdkInt = UsbDacMonitor.sdkInt,
            ).first
    }

    /** 组装直通状态进 PlaybackState（设备/格式/开关任一变化都走这里） */
    internal fun refreshBitPerfectState() : Unit = with(host) {
            alive() ?: return
            val carrierRate = lastDsdInfo?.dopCarrierRate
                ?.takeIf { currentSongIsDsd() }
            val next = BitPerfectLogic.state(
                enabled = effectOptions.usbBitPerfectEnabled,
                dopEnabled = effectOptions.dopEnabled,
                device = usbDac,
                output = probeFormat,
                dopCarrierRate = carrierRate,
                sdkInt = UsbDacMonitor.sdkInt,
            )
            next.takeUnless { it == _state.value.bitPerfect }
                ?.let { updateState { state -> state.copy(bitPerfect = it) } }
    }

    fun setHrtf(enabled: Boolean): Boolean = with(host) {
            alive() ?: return false
            val ok = spectrumProcessor.setHrtf(enabled)
            // 传感器与头部追踪共用：头追还开着就不能注销
            listOf(
                headTracker::stop,
                headTracker::start,
            )[(ok && enabled).asBit()]
                .takeIf { (ok && enabled) || !headTrackingOn }
                ?.invoke()
            // 只持久化意图：重启不自动开（传感器/耳机状态每次不同），界面靠 hrtfPendingRestore 提示手动打开；
            // 开成功/主动关掉后提示消失。开失败（不可用）不记意图——记了也只会每次启动都提示一个开不了的开关。
            val actuallyOn = enabled && ok
            persistEffectOptions { it.copy(hrtfWanted = actuallyOn) }
            updateState {
                it.copy(hrtfEnabled = actuallyOn, hrtfPendingRestore = false)
            }
            return ok
    }

    fun setHrtfListener(values: FloatArray) : Unit = with(host) {
            alive() ?: return
            values.takeIf {
                it.size >= 9 && it.all { value -> value.isFinite() }
            }?.let { spectrumProcessor.setHrtfListener(it) }
    }

    fun setVinyl(
        enabled: Boolean,
        amount: Float,
        tube: Boolean,
        noise: Boolean,
        wow: Boolean,
    ) : Unit = with(host) {
            alive() ?: return
            val safeAmount = amount.finiteCoerceIn(0f, 1f, 0f)
            spectrumProcessor.setVinyl(enabled, safeAmount, tube, noise, wow)
            persistEffectOptions {
                it.copy(
                    vinylEnabled = enabled,
                    vinylAmount = safeAmount,
                    vinylTube = tube,
                    vinylNoise = noise,
                    vinylWow = wow,
                )
            }
    }

    fun setGain(gain: Float) : Unit = with(host) {
            alive() ?: return
            // NaN 过 coerceIn 还是 NaN，乘到每个样本上就是整首静音/爆音
            val safe = gain.finiteOr(1f)
            val clamped = safe.coerceIn(SpectrumAudioProcessor.MIN_GAIN, SpectrumAudioProcessor.MAX_GAIN)
            masterGain = clamped
            applyGainChain()
            updateState { it.copy(gain = clamped) }
            // 主增益以音效偏好为准落盘：播放快照只在有队列时写，
            // 空队列时改增益以前存不下、重启就回 100%
            persistEffectOptions { it.copy(masterGain = clamped) }
            persist()
    }

    internal fun applyGainChain() : Unit = with(host) {
            bitPerfectActive.takeIf { it }?.let {
                // 直通：增益钉 1.0 且不许改样本（主增益/响度/听力上限全部旁路，
                // 界面明示听力上限同时失效）。增益契约 gain<=0/NaN 回退 1.0 在此恒满足。
                spectrumProcessor.gain = 1f
                spectrumProcessor.allowSampleModification = false
                return
            }
            val loudnessDb = listOf(0f, loudnessGainDbCurrent)[
                featureOptions.loudnessEnabled.asBit()
            ]
            val totalGain = masterGain * PlaybackFeatureMath.dbToGain(loudnessDb)
            // 听力保护封顶在唯一下发点强制：主增益/响度怎么调都绕不过上限；
            // 上限开着时必须允许改样本，否则封顶增益下发了也不生效（假封顶）
            spectrumProcessor.gain = com.yieyu.core.domain.util.HearingCare
                .cappedTotalGain(
                    totalGain,
                    featureOptions.hearingCapEnabled,
                    featureOptions.hearingCapDb,
                )
            spectrumProcessor.allowSampleModification =
                masterGain != 1f || featureOptions.loudnessEnabled ||
                    featureOptions.hearingCapEnabled
    }

    /** 音效参数改动统一落盘：setter 下发 native 的同时写偏好，重启按此恢复 */
    internal fun persistEffectOptions(transform: (AudioEffectOptions) -> AudioEffectOptions) : Unit = with(host) {
            // 以持久层最新值为基底（同 persistFeatureOptions）：备份 OVERWRITE
            // 恢复是直写偏好的，用播放器缓存整表覆盖会把刚恢复的音效抹回旧值
            effectOptions = transform(audioEffectSettings.options()).normalized()
            audioEffectSettings.update(effectOptions)
    }

    internal fun restoreAudioEffects() : Unit = with(host) {
            val options = effectOptions
            setEq(
                options.eqEnabled,
                options.eqGainsDb.toFloatArray(),
                options.eqPresetName,
                options.eqCustomName,
            )
            // 合成/导入 IR 恢复：先装 IR（套校准干湿），再下发用户存的效果量与干/湿覆盖校准值。IR 解析不到（文
            // 件被删等）如实回退内置载体房间，不假装自定义 IR 还在。
            val restored = options.irSourceKind
                .takeIf { it != AudioEffectOptions.IR_SOURCE_BUILTIN }
                ?.let {
                    setCustomIr(it, options.irSynthId, options.irImportedId)
                } == true
            restored.takeIf { it }?.let {
                setReverbWet(options.reverbWet)
                setReverbMix(options.reverbDry, options.reverbWetGain)
            } ?: options.reverbPreset.takeIf { it != 0 }?.let {
                setReverb(it, options.reverbWet)
                setReverbMix(options.reverbDry, options.reverbWetGain)
            }
            setSurround(options.surroundMode, options.surroundAmount, options.surroundSpeedHz)
            setVocal(options.vocalMode, options.vocalStrength)
            setMultiband(
                options.multibandEnabled,
                options.multibandPreset,
                options.multibandGainDb,
                options.multibandThresholdDb,
                options.multibandRatio,
                options.multibandExciter,
            )
            setExpander(
                options.expanderEnabled,
                options.expanderMode,
                options.expanderThresholdDb,
                options.expanderRatio,
                options.expanderAttackMs,
                options.expanderReleaseMs,
            )
            setAir(options.airEnabled, options.airAmount)
            setRoomEq(
                options.roomEqEnabled,
                options.roomEqProfileName,
                options.roomEqGainsDb,
                options.roomEqStrength,
            )
            setHeadphoneEq(
                options.headphoneEqEnabled,
                options.headphoneProfile,
                options.headphoneStrength,
            )
            setCrossfeed(options.crossfeedStrength)
            setOrbit8d(
                options.orbit8dEnabled, options.orbit8dSpeedHz, options.orbit8dStrength,
            )
            setChannelBalance(
                options.channelBalance,
                MonoMode.fromOrdinal(options.monoMode),
            )
            setRestore(
                options.declipEnabled, options.declipStrength,
                options.denoiseEnabled, options.denoiseStrength,
            )
            setVinyl(
                options.vinylEnabled,
                options.vinylAmount,
                options.vinylTube,
                options.vinylNoise,
                options.vinylWow,
            )
            hiresProcessor.targetRate = listOf(options.hiresTarget, 0)[
                options.usbBitPerfectEnabled.asBit()
            ]
            // 个人 HRTF 档案按持久化恢复（头追不自动开传感器，见字段注释）；
            // 空间链合成一次：手动锚点 + 个人 HRTF 独占 ITD/头影的剥离就位
            applySpatialChain()
    }

    internal fun persistFeatureOptions(transform: (PlaybackOptions) -> PlaybackOptions) : Unit = with(host) {
            // 以持久层最新值为基底：设置页有几个开关是直写偏好的，
            // 用缓存的 featureOptions 整表覆盖会把它们（及车载歌词/省流量）抹回旧值
            featureOptions = transform(playbackSettings.options()).normalized()
            playbackSettings.update(featureOptions)
    }

    /** 倍速（保调）+ 变调一起下发：Media3 Sonic 做时间拉伸/音高搬移 */
    internal fun applyPlaybackParameters() : Unit = with(host) {
            runCatching {
                exoPlayer.playbackParameters = PlaybackParameters(
                    featureOptions.speed,
                    PlaybackFeatureMath.pitchRatio(featureOptions.pitchSemitones),
                )
            }
    }

    fun setSpeed(speed: Float) : Unit = with(host) {
            alive() ?: return
            persistFeatureOptions { it.copy(speed = speed) }
            applyPlaybackParameters()
            updateState { it.copy(speed = featureOptions.speed) }
    }

    fun setSpeedTransient(speed: Float) : Unit = with(host) {
            alive() ?: return
            val clamped = speed.coerceIn(0.5f, 2.0f)
            runCatching {
                exoPlayer.playbackParameters = PlaybackParameters(
                    clamped,
                    PlaybackFeatureMath.pitchRatio(featureOptions.pitchSemitones),
                )
            }
            updateState { it.copy(speed = clamped) }
    }

    fun setPitchSemitones(semitones: Int) : Unit = with(host) {
            alive() ?: return
            persistFeatureOptions { it.copy(pitchSemitones = semitones) }
            applyPlaybackParameters()
            updateState { it.copy(pitchSemitones = featureOptions.pitchSemitones) }
    }

    fun setCrossfadeMs(ms: Int) : Unit = with(host) {
            alive() ?: return
            persistFeatureOptions { it.copy(crossfadeMs = ms) }
            featureOptions.crossfadeMs.takeIf { it <= 0 }?.let {
                fadeInJob?.cancel()
                setEnvelopeVolume(1f)
            }
            updateState { it.copy(crossfadeMs = featureOptions.crossfadeMs) }
    }

    fun setGaplessEnabled(enabled: Boolean) : Unit = with(host) {
            alive() ?: return
            persistFeatureOptions { it.copy(gaplessEnabled = enabled) }
            updateState { it.copy(gaplessEnabled = enabled) }
            enabled.takeIf { it }?.let { prefetchAhead() }
    }

    fun setLoudness(enabled: Boolean, targetDb: Float) : Unit = with(host) {
            alive() ?: return
            persistFeatureOptions { it.copy(loudnessEnabled = enabled, loudnessTargetDb = targetDb) }
            loudnessGainDbCurrent = listOf(loudnessGainDbCurrent, 0f)[(!enabled).asBit()]
            applyGainChain()
            updateState {
                it.copy(
                    loudnessEnabled = featureOptions.loudnessEnabled,
                    loudnessTargetDb = featureOptions.loudnessTargetDb,
                    loudnessGainDb = loudnessGainDbCurrent.takeIf { enabled },
                )
            }
    }

    fun setHearingCap(enabled: Boolean, capDb: Float) : Unit = with(host) {
            alive() ?: return
            persistFeatureOptions {
                it.copy(hearingCapEnabled = enabled, hearingCapDb = capDb)
            }
            applyGainChain()
            updateState {
                it.copy(
                    hearingCapEnabled = featureOptions.hearingCapEnabled,
                    hearingCapDb = featureOptions.hearingCapDb,
                )
            }
    }

    fun setVocal(mode: Int, strength: Float) : Unit = with(host) {
            alive() ?: return
            val safeMode = mode.coerceIn(0, 2)
            val safeStrength = strength.finiteCoerceIn(0f, 1f, 0.8f)
            spectrumProcessor.setVocal(safeMode, safeStrength)
            persistEffectOptions { it.copy(vocalMode = safeMode, vocalStrength = safeStrength) }
            updateState { it.copy(vocalMode = safeMode, vocalStrength = safeStrength) }
    }

    fun setHeadphoneEq(enabled: Boolean, profile: Int, strength: Float) : Unit = with(host) {
            alive() ?: return
            val safeProfile = profile.coerceIn(
                0,
                com.yieyu.core.nativebridge.NativeHeadphoneEq.PROFILES.lastIndex,
            )
            val safeStrength = strength.finiteCoerceIn(0f, 1f, 1f)
            spectrumProcessor.setHeadphoneEq(enabled, safeProfile, safeStrength)
            persistEffectOptions {
                it.copy(
                    headphoneEqEnabled = enabled,
                    headphoneProfile = safeProfile,
                    headphoneStrength = safeStrength,
                )
            }
            updateState {
                it.copy(
                    headphoneEqEnabled = enabled,
                    headphoneProfile = safeProfile,
                    headphoneStrength = safeStrength,
                )
            }
    }

    fun setMultiband(
        enabled: Boolean,
        preset: Int,
        gainDb: List<Float>,
        thresholdDb: List<Float>,
        ratio: List<Float>,
        exciter: Float,
    ) : Unit = with(host) {
            alive() ?: return
            val safePreset = preset.coerceIn(0, AudioEffectOptions.MULTIBAND_PRESET_CUSTOM)
            val params = NativeMultiband.Params(
                gainDb = gainDb,
                thresholdDb = thresholdDb,
                ratio = ratio,
                exciter = exciter,
            ).normalized()
            spectrumProcessor.setMultiband(enabled, params)
            persistEffectOptions {
                it.copy(
                    multibandEnabled = enabled,
                    multibandPreset = safePreset,
                    multibandGainDb = params.gainDb,
                    multibandThresholdDb = params.thresholdDb,
                    multibandRatio = params.ratio,
                    multibandExciter = params.exciter,
                )
            }
            updateState {
                it.copy(
                    multibandEnabled = enabled,
                    multibandPreset = safePreset,
                    multibandGainDb = params.gainDb,
                    multibandThresholdDb = params.thresholdDb,
                    multibandRatio = params.ratio,
                    multibandExciter = params.exciter,
                )
            }
    }

    fun setExpander(
        enabled: Boolean,
        mode: Int,
        thresholdDb: Float,
        ratio: Float,
        attackMs: Float,
        releaseMs: Float,
    ) : Unit = with(host) {
            alive() ?: return
            val params = NativeExpander.Params(
                mode = mode,
                thresholdDb = thresholdDb,
                ratio = ratio,
                attackMs = attackMs,
                releaseMs = releaseMs,
            ).normalized()
            spectrumProcessor.setExpander(enabled, params)
            persistEffectOptions {
                it.copy(
                    expanderEnabled = enabled,
                    expanderMode = params.mode,
                    expanderThresholdDb = params.thresholdDb,
                    expanderRatio = params.ratio,
                    expanderAttackMs = params.attackMs,
                    expanderReleaseMs = params.releaseMs,
                )
            }
            updateState {
                it.copy(
                    expanderEnabled = enabled,
                    expanderMode = params.mode,
                    expanderThresholdDb = params.thresholdDb,
                    expanderRatio = params.ratio,
                    expanderAttackMs = params.attackMs,
                    expanderReleaseMs = params.releaseMs,
                )
            }
    }

    /** 空气感激励：下发处理器 + 持久化。挂多段压缩后、混响前，谐波先生成再进空间效果。 */
    fun setAir(enabled: Boolean, amount: Float) : Unit = with(host) {
            alive() ?: return
            val safeAmount = amount.finiteCoerceIn(0f, 1f, 0.5f)
            spectrumProcessor.setAir(enabled, safeAmount)
            persistEffectOptions { it.copy(airEnabled = enabled, airAmount = safeAmount) }
            updateState { it.copy(airEnabled = enabled, airAmount = safeAmount) }
    }

    fun setRoomEq(
        enabled: Boolean,
        profileName: String?,
        gainsDb: List<Float>,
        strength: Float,
    ) : Unit = with(host) {
            alive() ?: return
            val safeStrength = strength.finiteCoerceIn(0f, 1f, 1f)
            val safeGains = List(AudioEffectOptions.EQ_BAND_COUNT) { index ->
                val db = gainsDb.getOrNull(index) ?: 0f
                db.finiteCoerceIn(-12f, 6f, 0f)
            }
            spectrumProcessor.setRoomEq(
                enabled,
                FloatArray(safeGains.size) { safeGains[it] * safeStrength },
            )
            persistEffectOptions {
                it.copy(
                    roomEqEnabled = enabled,
                    roomEqProfileName = profileName,
                    roomEqGainsDb = safeGains,
                    roomEqStrength = safeStrength,
                )
            }
            updateState {
                it.copy(
                    roomEqEnabled = enabled,
                    roomEqProfileName = profileName,
                    roomEqStrength = safeStrength,
                )
            }
    }

    fun setHqStretch(enabled: Boolean) : Unit = with(host) {
            alive() ?: return
            processorChain.setHqEnabled(enabled)
            persistFeatureOptions { it.copy(hqStretch = enabled) }
            updateState { it.copy(hqStretch = enabled) }
    }

    /** Crossfeed 串音：下发处理器 + 持久化音效偏好 */
    fun setCrossfeed(strength: Float) : Unit = with(host) {
            alive() ?: return
            val safeStrength = strength.finiteCoerceIn(0f, 1f, 0f)
            spectrumProcessor.setCrossfeed(safeStrength)
            persistEffectOptions { it.copy(crossfeedStrength = safeStrength) }
            updateState { it.copy(crossfeedStrength = safeStrength) }
    }

    /** 8D 旋转：下发处理器 + 持久化音效偏好 */
    fun setOrbit8d(enabled: Boolean, speedHz: Float, strength: Float) : Unit = with(host) {
            alive() ?: return
            val safeSpeed = speedHz.finiteCoerceIn(0.02f, 0.5f, 0.08f)
            val safeStrength = strength.finiteCoerceIn(0f, 1f, 0.8f)
            spectrumProcessor.setOrbit8d(enabled, safeSpeed, safeStrength)
            persistEffectOptions {
                it.copy(
                    orbit8dEnabled = enabled,
                    orbit8dSpeedHz = safeSpeed,
                    orbit8dStrength = safeStrength,
                )
            }
            updateState {
                it.copy(
                    orbit8dEnabled = enabled,
                    orbit8dSpeedHz = safeSpeed,
                    orbit8dStrength = safeStrength,
                )
            }
    }

    /** 相位/电平分析快照：直通抽头，UI 节流调用 */
    fun analyzerSnapshot(): com.yieyu.core.nativebridge.AnalyzerSnapshot? = with(host) {
            alive()?.let { spectrumProcessor.analyzeStereo() }
    }

    fun setSpatialPlacement(
        enabled: Boolean,
        x: Float,
        y: Float,
        persist: Boolean,
    ) : Unit = with(host) {
            alive() ?: return
            val safeX = x.finiteCoerceIn(-1f, 1f, 0f)
            val safeY = y.finiteCoerceIn(-1f, 1f, 0f)
            spatialState = SpatialPlacementState(enabled, safeX, safeY)
            persist.takeIf { it }
                ?.let { spatialPlacementStore.save(spatialState) }
            applySpatialChain()
            updateState {
                it.copy(spatialEnabled = enabled, spatialX = safeX, spatialY = safeY)
            }
    }

    internal fun applySpatialChain() : Unit = with(host) {
            val options = effectOptions
            val result = HeadTrackingLogic.solveSpatialChain(
                manualEnabled = spatialState.enabled,
                manualX = spatialState.x,
                manualY = spatialState.y,
                headTrackingEnabled = headTrackingOn,
                headYawRad = smoothedHeadYawRad,
                sensitivity = headTrackingSensitivity,
                personalHrtfOwnsBinaural = options.personalHrtfEnabled,
            )
            spatialProcessor.setParams(result.params)
            personalHrtfProcessor.setConfig(
                enabled = options.personalHrtfEnabled,
                profile = listOf(
                    PersonalHrtfProfile.GENERIC,
                    PersonalHrtfProfile(
                        headCircumferenceCm = options.personalHrtfHeadCircumferenceCm,
                        earHeightMm = options.personalHrtfEarHeightMm,
                        earWidthMm = options.personalHrtfEarWidthMm,
                    ),
                )[options.personalHrtfAbPersonal.asBit()],
                azimuthRad = result.azimuthRad,
            )
    }

    fun setHeadTracking(enabled: Boolean, sensitivity: Float): Boolean = with(host) {
            alive() ?: return false
            headTrackingSensitivity = HeadTrackingLogic.clampSensitivity(sensitivity)
            enabled.takeIf { it && !headTracker.available }?.let {
                // 无传感器如实不可用：不记意图、不假装开启
                headTrackingOn = false
                persistEffectOptions {
                    it.copy(
                        headTrackingWanted = false,
                        headTrackingSensitivity = headTrackingSensitivity,
                    )
                }
                updateState {
                    it.copy(
                        headTrackingEnabled = false,
                        headTrackingAvailable = false,
                        headTrackingPendingRestore = false,
                        headTrackingSensitivity = headTrackingSensitivity,
                    )
                }
                applySpatialChain()
                return false
            }
            val wasOn = headTrackingOn
            headTrackingOn = enabled
            // 开启即校准：当前朝向为正前，平滑器归零不跳变。
            // 已开着时重复调用（调灵敏度）不重新校准、不重启传感器。
            enabled.takeIf { it && !wasOn }?.let {
                headYawSmoother.reset()
                smoothedHeadYawRad = 0f
                lastHeadPoseNanos = 0L
                _headYawDegrees.value = 0f
                headTracker.start()
                headTracker.recalibrate()
            } ?: enabled.takeIf {
                !it && wasOn && !_state.value.hrtfEnabled
            }?.let {
                // 关且 Steam HRTF 也没在用传感器：注销，零耗电
                headTracker.stop()
                smoothedHeadYawRad = 0f
                _headYawDegrees.value = 0f
            }
            persistEffectOptions {
                it.copy(
                    headTrackingWanted = enabled,
                    headTrackingSensitivity = headTrackingSensitivity,
                )
            }
            applySpatialChain()
            updateState {
                it.copy(
                    headTrackingEnabled = enabled,
                    headTrackingAvailable = headTracker.available,
                    headTrackingPendingRestore = false,
                    headTrackingSensitivity = headTrackingSensitivity,
                )
            }
            return enabled
    }

    fun calibrateHeadTracking() : Unit = with(host) {
            alive() ?: return
            headTrackingOn.takeIf { it } ?: return
            headTracker.recalibrate()
            headYawSmoother.reset()
            smoothedHeadYawRad = 0f
            _headYawDegrees.value = 0f
            applySpatialChain()
    }

    fun setPersonalHrtf(
        enabled: Boolean,
        abPersonal: Boolean,
        headCircumferenceCm: Float,
        earHeightMm: Float,
        earWidthMm: Float,
        persist: Boolean,
    ) : Unit = with(host) {
            alive() ?: return
            val profile = PersonalHrtfProfile(
                headCircumferenceCm, earHeightMm, earWidthMm,
            ).normalized()
            val transform: (AudioEffectOptions) -> AudioEffectOptions = {
                it.copy(
                    personalHrtfEnabled = enabled,
                    personalHrtfAbPersonal = abPersonal,
                    personalHrtfHeadCircumferenceCm = profile.headCircumferenceCm,
                    personalHrtfEarHeightMm = profile.earHeightMm,
                    personalHrtfEarWidthMm = profile.earWidthMm,
                )
            }
            persist.takeIf { it }?.let { persistEffectOptions(transform) }
                ?: run {
                    // 拖滑杆预览：只改内存快照下发，不落盘（松手 persist=true 提交）
                    effectOptions = transform(effectOptions).normalized()
                }
            applySpatialChain()
            updateState {
                it.copy(
                    personalHrtfEnabled = enabled,
                    personalHrtfAbPersonal = abPersonal,
                    personalHrtfHeadCircumferenceCm = profile.headCircumferenceCm,
                    personalHrtfEarHeightMm = profile.earHeightMm,
                    personalHrtfEarWidthMm = profile.earWidthMm,
                )
            }
    }

    /** 修复（去削波+降噪）：下发处理器 + 持久化音效偏好 */
    fun setRestore(
        declipEnabled: Boolean,
        declipStrength: Float,
        denoiseEnabled: Boolean,
        denoiseStrength: Float,
    ) : Unit = with(host) {
            alive() ?: return
            val safeDeclip = declipStrength.finiteCoerceIn(0f, 1f, 0.7f)
            val safeDenoise = denoiseStrength.finiteCoerceIn(0f, 1f, 0.5f)
            spectrumProcessor.setRestore(
                declipEnabled, safeDeclip, denoiseEnabled, safeDenoise,
            )
            persistEffectOptions {
                it.copy(
                    declipEnabled = declipEnabled,
                    declipStrength = safeDeclip,
                    denoiseEnabled = denoiseEnabled,
                    denoiseStrength = safeDenoise,
                )
            }
            updateState {
                it.copy(
                    declipEnabled = declipEnabled,
                    declipStrength = safeDeclip,
                    denoiseEnabled = denoiseEnabled,
                    denoiseStrength = safeDenoise,
                )
            }
    }

    /** 首尾静音裁剪开关：持久化；裁剪动作在 featureTicker 里按检测结果执行 */
    fun setSilenceTrim(enabled: Boolean) : Unit = with(host) {
            alive() ?: return
            persistFeatureOptions { it.copy(silenceTrimEnabled = enabled) }
            updateState { it.copy(silenceTrimEnabled = enabled) }
    }

    /** 左右平衡 + 单耳混音：下发处理器（下一块缓冲生效）+ 持久化音效偏好 */
    fun setChannelBalance(balance: Float, monoMode: MonoMode) : Unit = with(host) {
            alive() ?: return
            balanceProcessor.set(balance, monoMode)
            val safeBalance = balanceProcessor.balance
            persistEffectOptions {
                it.copy(channelBalance = safeBalance, monoMode = monoMode.ordinal)
            }
            updateState { it.copy(channelBalance = safeBalance, monoMode = monoMode) }
    }

    fun setPodcastMode(enabled: Boolean, skipSilence: Boolean) : Unit = with(host) {
            alive() ?: return
            persistFeatureOptions {
                it.copy(podcastMode = enabled, podcastSkipSilence = skipSilence)
            }
            applySkipSilence()
            updateState { it.copy(podcastMode = enabled, podcastSkipSilence = skipSilence) }
            enabled.takeIf { it && !featureOptions.hqStretch }
                ?.let { setHqStretch(true) }
            refreshPodcastStateForCurrent()
    }

    /** 跳过静音唯一下发点：只在播客模式下生效，听歌时不跳 */
    internal fun applySkipSilence() : Unit = with(host) {
            runCatching {
                exoPlayer.skipSilenceEnabled =
                    featureOptions.podcastMode && featureOptions.podcastSkipSilence
            }
    }

    // 播客动作只认「播客模式开 + 当前本地曲」，其余一律不动作
    internal fun podcastLocalSong(song: Song?): Song? = with(host) {
            song?.takeIf { featureOptions.podcastMode && it.isLocalFile() }
    }

    fun addPodcastBookmark(note: String): Boolean = with(host) {
            alive() ?: return false
            val song = podcastLocalSong(_state.value.currentSong) ?: return false
            val added = podcastStore.addBookmark(
                song, exoPlayer.currentPosition.coerceAtLeast(0L), note,
            )
            added.takeIf { it }?.let { refreshPodcastStateForCurrent() }
            return added
    }

    fun removePodcastBookmark(positionMs: Long) : Unit = with(host) {
            val song = _state.value.currentSong ?: return
            podcastStore.removeBookmark(song.id, positionMs)
            refreshPodcastStateForCurrent()
    }

    fun addPodcastChapter(title: String): Boolean = with(host) {
            alive() ?: return false
            val song = podcastLocalSong(_state.value.currentSong) ?: return false
            val added = podcastStore.addChapter(
                song,
                exoPlayer.currentPosition.coerceAtLeast(0L),
                title,
                embedded = _state.value.podcastChapters.filter { it.embedded },
            )
            added.takeIf { it }?.let { refreshPodcastStateForCurrent() }
            return added
    }

    fun removePodcastChapter(startMs: Long) : Unit = with(host) {
            val song = _state.value.currentSong ?: return
            podcastStore.removeChapter(song.id, startMs)
            refreshPodcastStateForCurrent()
    }

    /** 倒放渲染：IO 线程整首解码翻转落盘（缓存命中直接回） */
    suspend fun renderReversed(
        song: Song,
        onProgress: (Float) -> Unit,
    ): Song = with(host) {
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            ReverseRenderer(appContext).render(song, onProgress).song
        }
    }

    /** 当前曲的书签/章节进状态：书签同步读存储，内嵌章节 IO 读文件头后合并 */
    internal fun refreshPodcastStateForCurrent() : Unit = with(host) {
            val song = podcastLocalSong(_state.value.currentSong) ?: run {
                clearPodcastStateIfShown()
                return
            }
            val entry = podcastStore.entry(song.id)
            updateState {
                it.copy(
                    podcastBookmarks = entry?.bookmarks ?: emptyList(),
                    podcastChapters = PodcastLogic.mergeChapters(
                        embedded = it.podcastChapters.filter { chapter -> chapter.embedded },
                        manual = entry?.chapters ?: emptyList(),
                    ),
                )
            }
            scope.launch(Dispatchers.IO) { loadEmbeddedChapters(song) }
    }

    /** 非播客/非本地曲：书签章节清掉（本来就空时不发无谓状态） */
    internal fun clearPodcastStateIfShown() : Unit = with(host) {
            _state.value.takeIf {
                it.podcastBookmarks.isNotEmpty() ||
                    it.podcastChapters.isNotEmpty()
            } ?: return
            updateState {
                it.copy(podcastBookmarks = emptyList(), podcastChapters = emptyList())
            }
    }

    /** 内嵌章节 IO 读完后与手动章节合并；切歌/关播客后旧结果作废，不串到新歌上 */
    internal fun loadEmbeddedChapters(song: Song) : Unit = with(host) {
            val songKey = keyOf(song)
            val embedded = podcastStore.loadEmbeddedChapters(song)
            alive() ?: return
            featureOptions.podcastMode.takeIf { it } ?: return
            _state.value.currentSong?.takeIf { keyOf(it) == songKey }
                ?: return
            val manual = podcastStore.entry(song.id)?.chapters ?: emptyList()
            updateState {
                it.copy(podcastChapters = PodcastLogic.mergeChapters(embedded, manual))
            }
    }

    /** 播客进度落盘（模式开 + 本地/已下载才记；存储层再判一次本地） */
    internal fun recordPodcastProgress(song: Song?, positionMs: Long, durationMs: Long) : Unit = with(host) {
            podcastLocalSong(song)?.let {
                podcastStore.recordProgress(it, positionMs, durationMs)
            }
    }

    internal fun featureTicker(positionMs: Long, durationMs: Long) : Unit = with(host) {
            val snapshot = _state.value
            val playing = exoPlayer.isPlaying
            recordPodcastProgressThrottled(snapshot, positionMs, durationMs, playing)
            val songKey = snapshot.currentSong?.let { keyOf(it) }
            tryAbLoop(snapshot, songKey, positionMs, playing)
                .takeIf { it }?.let { return }
            ensureWaveformTarget(songKey, positionMs, durationMs)
            songKey?.takeIf {
                playing && !bitPerfectActive &&
                    featureOptions.silenceTrimEnabled
            }?.takeIf {
                silenceTrimTicker(positionMs, durationMs, snapshot, it)
            }?.let { return }
            val remaining = durationMs.takeIf { it > 0L }
                ?.let { it - positionMs } ?: -1L
            // 定时「播完本曲停」：曲尾 400ms 内暂停，不等它推进到下一首
            Unit.takeIf {
                playing && snapshot.sleepAfterCurrent &&
                    remaining in 0..ExoMusicPlayer.SLEEP_END_WINDOW_MS &&
                    sleepTargetKey == songKey
            }?.let {
                cancelSleepTimer()
                pause()
                return
            }
            // 淡出包络（淡入 job 在跑时不抢音量）
            val fadeMs = featureOptions.crossfadeMs
            Unit.takeIf {
                fadeMs > 0 && playing && remaining >= 0L &&
                    fadeInJob?.isActive != true
            }?.let {
                setEnvelopeVolume(
                    PlaybackFeatureMath.fadeOutVolume(remaining, fadeMs),
                )
            }
            // 无缝：曲尾 45s 内再确保一次下一首直链（防预取时直链已过期）
            Unit.takeIf {
                featureOptions.gaplessEnabled && playing &&
                    remaining in 0..ExoMusicPlayer.GAPLESS_NEAR_END_MS
            }?.let { ensureGaplessNext() }
            analysisTicker(playing)
    }

    /** 播客进度节流落盘：播放中每 5 秒记一次，进程被杀最多丢 5 秒 */
    internal fun recordPodcastProgressThrottled(
        snapshot: PlaybackState,
        positionMs: Long,
        durationMs: Long,
        playing: Boolean,
    ) : Unit = with(host) {
            Unit.takeIf { playing && featureOptions.podcastMode }
                ?: return
            val now = SystemClock.elapsedRealtime()
            now.takeIf { it - lastPodcastRecordMs >= 5_000L } ?: return
            lastPodcastRecordMs = now
            recordPodcastProgress(snapshot.currentSong, positionMs, durationMs)
    }

    internal fun ensureWaveformTarget(songKey: String?, positionMs: Long, durationMs: Long) : Unit = with(host) {
            songKey ?: return
            durationMs.takeIf {
                waveformTargetDurationMs <= 0L && it > 0L
            } ?: return
            waveformTargetDurationMs = durationMs
            spectrumProcessor.setWaveformTarget(durationMs, positionMs, reset = true)
    }

    internal fun silenceTrimTicker(
        positionMs: Long,
        durationMs: Long,
        snapshot: PlaybackState,
        songKey: String,
    ): Boolean = with(host) {
            val trim = spectrumProcessor.silenceTrimMs() ?: return false
            val headEnd = trim.headEndMs
            headEnd?.takeIf {
                it > 0L && headTrimmedKey != songKey &&
                    positionMs < it - ExoMusicPlayer.HEAD_TRIM_MARGIN_MS
            }?.let { end ->
                headTrimmedKey = songKey
                seekInternal(end, resetAnalysis = false)
                _positionMs.value = end
                return true
            }
            val tailStart = trim.tailStartMs?.takeIf {
                durationMs > 0L && it < durationMs &&
                    positionMs >= it && tailTrimmedKey != songKey
            } ?: return false
            tailTrimmedKey = songKey
            applyPlayMode(snapshot.playMode)
            when {
                // 定时「播完本曲停」优先于切歌：尾部静音起点就是这首的终点
                snapshot.sleepAfterCurrent && sleepTargetKey == songKey -> {
                    cancelSleepTimer()
                    pause()
                }
                // 单曲循环：跳回内容起点重播（首部静音也一并跳过）
                snapshot.playMode == PlayMode.SINGLE_LOOP -> {
                    headTrimmedKey = songKey
                    val target = headEnd?.takeIf { it > 0L } ?: 0L
                    seekInternal(target, resetAnalysis = false)
                    _positionMs.value = target
                    // 下一圈尾部还要能再触发
                    tailTrimmedKey = null
                }
                exoPlayer.hasNextMediaItem() -> {
                    exoPlayer.seekToNextMediaItem()
                    startPlayback()
                    prefetchAhead()
                }
                // 队列到头：seek 到曲尾触发自然结束（isCompleted/淡出收尾走原路）
                else -> seekInternal(durationMs, resetAnalysis = false)
            }
            return true
    }

    internal fun analysisTicker(playing: Boolean) : Unit = with(host) {
            analysisTick++
            spectrumProcessor.loudnessSnapshot()?.let { publishLoudness(it, playing) }
            Unit.takeIf { playing && analysisTick % 2L == 0L }
                ?.let { chordTicker() }
            analysisTick.takeIf { it % ExoMusicPlayer.WAVEFORM_TICKS_PER_UPDATE == 0L }
                ?.let {
                    tempoKeyTicker()
                    publishWaveformIfChanged()
                }
    }

    /** 响度增益决策 + 实测值/假无损摘要进状态（量化到 0.1，没变不发） */
    internal fun publishLoudness(loudness: NativeLoudness.Snapshot, playing: Boolean) : Unit = with(host) {
            applyLoudnessGain(loudness, playing)
            val measuredShown = listOf(loudness.integratedLufs, loudness.shortTermLufs)
                .firstOrNull { it.isFinite() }
                ?.quantizedShown()
            val peakShown = loudness.truePeakDbtp.takeIf { it.isFinite() }?.quantizedShown()
            val gainShown = loudnessGainDbCurrent
                .takeIf { featureOptions.loudnessEnabled }
                ?.let { kotlin.math.round(it * 10f) / 10f }
            val summary = spectrumProcessor.losslessReport().summary
            val current = _state.value
            val unchanged = current.loudnessMeasuredLufs == measuredShown &&
                current.truePeakDbtp == peakShown &&
                current.loudnessGainDb == gainShown &&
                current.losslessSummary == summary
            unchanged.takeUnless { it } ?: return
            updateState {
                it.copy(
                    loudnessMeasuredLufs = measuredShown,
                    truePeakDbtp = peakShown,
                    loudnessGainDb = gainShown,
                    losslessSummary = summary,
                )
            }
    }

    internal fun applyLoudnessGain(loudness: NativeLoudness.Snapshot, playing: Boolean) : Unit = with(host) {
            Unit.takeIf { featureOptions.loudnessEnabled && playing }
                ?: return
            val next = PlaybackFeatureMath.loudnessDecisionDb(
                currentDb = loudnessGainDbCurrent,
                integratedLufs = loudness.integratedLufs,
                shortTermLufs = loudness.shortTermLufs,
                truePeakDbtp = loudness.truePeakDbtp,
                targetLufs = featureOptions.loudnessTargetDb,
                elapsedSeconds = loudness.durationSeconds,
                dtSeconds = ExoMusicPlayer.PROGRESS_INTERVAL_MS / 1000f,
            ) ?: return
            next.takeIf {
                kotlin.math.abs(it - loudnessGainDbCurrent) > 0.001f
            } ?: return
            loudnessGainDbCurrent = next
            applyGainChain()
    }

    /** 波形快照覆盖变化才发，免得叶子无谓重组 */
    internal fun publishWaveformIfChanged() : Unit = with(host) {
            val snap = spectrumProcessor.waveformSnapshot() ?: return
            snap.takeIf {
                kotlin.math.abs(it.coverage - _waveform.value.coverage) >
                    0.0005f
            } ?: return
            _waveform.value = WaveformState(snap.peaks, snap.coverage)
    }

    internal fun chordTicker() : Unit = with(host) {
            _state.value.currentSong ?: return
            val chroma = spectrumProcessor.chromaSnapshot()
            val estimate = chroma?.let {
                com.yieyu.core.domain.util.ChordDetection.estimate(it)
            }
            val shown = chordTracker.update(estimate)
            val current = _state.value
            Unit.takeIf {
                current.chordLabel != shown?.label ||
                    current.chordSummary != shown?.summary
            }?.let {
                updateState {
                    it.copy(
                        chordLabel = shown?.label,
                        chordSummary = shown?.summary,
                    )
                }
            }
    }

    internal fun tempoKeyTicker() : Unit = with(host) {
            val song = _state.value.currentSong ?: return
            val key = keyOf(song)
            key.takeUnless { it == tempoKeyFromCacheKey } ?: return
            val snap = spectrumProcessor.tempoKeySnapshot()
            val features = SongAudioFeatures(
                bpm = snap.bpm.takeIf { snap.hasBpm },
                bpmConfidence = snap.bpmConfidence,
                keyPc = snap.keyPc.takeIf { snap.hasKey },
                keyMinor = snap.keyMinor,
                keyConfidence = snap.keyConfidence,
                energy = snap.energy,
                analyzedSeconds = snap.analyzedSeconds,
            )
            val current = _state.value
            // 切歌竞态：轮询期间已换曲就丢弃，别把上一首特征写到新曲上
            current.currentSong?.takeIf { keyOf(it) == key } ?: return
            Unit.takeIf {
                current.tempoSummary != snap.bpmSummary ||
                    current.keySummary != snap.keySummary ||
                    current.audioFeatures != features
            }?.let {
                updateState {
                    it.copy(
                        audioFeatures = features,
                        tempoSummary = snap.bpmSummary,
                        keySummary = snap.keySummary,
                    )
                }
            }
            tempoKeyCache.put(key, features).takeIf { it }
                ?.let { scope.launch { tempoKeyCache.persist() } }
    }

    internal fun resetSpectrum() : Unit = with(host) {
            _spectrum.value = FloatArray(NativeAudioBridge.BIN_COUNT)
    }
}

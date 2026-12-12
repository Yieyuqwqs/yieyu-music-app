package com.yieyu.core.player.audio

import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import androidx.media3.exoplayer.audio.SonicAudioProcessor

/**
 * 处理器链：自定义处理器（抽头效果链/升频）→ 静音跳过 → Sonic → 相位声码器。
 *
 * 与 Media3 默认链的唯一区别：倍速/变调有两条实现路由——
 * - 高质量关（默认）：Sonic 做时间拉伸/音高搬移，声码器参数中性整段停用，
 *   行为与默认链逐项一致；
 * - 高质量开且声码器可用：Sonic 参数中性停用，声码器接管 speed/pitch，
 *   音色更好，代价约 93ms 固定延迟（44.1k）；
 * - 高质量开但声码器不可用（so 缺失/非 PCM16 格式）：自动回退 Sonic，
 *   倍速/变调照常生效，不假装高质量在跑（UI 另有标注）。
 *
 * 进度语义两条路严格一致：[getMediaDuration] 恒为 playout × speed
 * （Sonic 内部同式），position 始终是媒体时间。切换高质量开关或
 * 改倍速时公式不变，进度/歌词时钟不跳；只有听感延迟差约 93ms。
 *
 * 入口只有一套：ExoPlayer.playbackParameters 照常下发到本链，
 * 路由在链内完成，UI/播放器层不感知两条实现。
 */
class YieyuAudioProcessorChain(
    customProcessors: Array<AudioProcessor>,
    private val vocoder: VocoderAudioProcessor,
) : DefaultAudioSink.AudioProcessorChain {

    private val silenceSkipping = SilenceSkippingAudioProcessor()
    private val sonic = SonicAudioProcessor()

    private val processors: Array<AudioProcessor> =
        customProcessors + silenceSkipping + sonic + vocoder

    @Volatile
    private var hqEnabled: Boolean = false

    @Volatile
    private var parameters: PlaybackParameters = PlaybackParameters.DEFAULT

    /**
     * USB DAC 直通旁路：Sonic/声码器强制中性、静音跳过强制关，
     * 倍速/变调设置保留但不生效（样本一个不动）。关掉后按原参数恢复。
     */
    @Volatile
    var bypass: Boolean = false
        private set

    @Volatile
    private var skipSilenceWanted: Boolean = false

    fun setBypass(enabled: Boolean) {
        bypass = enabled
        silenceSkipping.setEnabled(!enabled && skipSilenceWanted)
        route()
    }

    /** 当前是否真的走声码器（高质量开且内核可用） */
    val hqActive: Boolean
        get() = hqEnabled && vocoder.usable

    init {
        // 格式变化导致声码器可用性翻转时重新路由（float 格式回退 Sonic 等）
        vocoder.onUsabilityChanged = { route() }
    }

    /** 高质量开关（UI 线程调）：立即按当前倍速/变调重新路由 */
    fun setHqEnabled(enabled: Boolean) {
        hqEnabled = enabled
        // 声码器内核按需建/释放：默认关时 configure 不建 native 内核
        vocoder.setHqWanted(enabled)
        route()
    }

    override fun getAudioProcessors(): Array<AudioProcessor> = processors

    override fun applyPlaybackParameters(
        playbackParameters: PlaybackParameters,
    ): PlaybackParameters {
        parameters = playbackParameters
        route()
        return playbackParameters
    }

    override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean): Boolean {
        skipSilenceWanted = skipSilenceEnabled
        // 直通旁路时静音跳过必须关（跳静音就是改样本流）；意图保留，退出直通恢复
        val effective = skipSilenceEnabled && !bypass
        silenceSkipping.setEnabled(effective)
        return effective
    }

    override fun getMediaDuration(playoutDuration: Long): Long =
        if (hqActive) {
            // 与 Sonic 内部同式：媒体时长 = 播放时长 × speed
            (playoutDuration * parameters.speed).toLong()
        } else {
            sonic.getMediaDuration(playoutDuration)
        }

    override fun getSkippedOutputFrameCount(): Long =
        silenceSkipping.getSkippedFrames()

    /** 把当前 speed/pitch 下发到选中的那条实现，另一条置中性停用 */
    private fun route() {
        if (bypass) {
            sonic.setSpeed(1f)
            sonic.setPitch(1f)
            vocoder.setSpeedPitch(1f, 1f)
            return
        }
        val params = parameters
        if (hqEnabled && vocoder.usable) {
            sonic.setSpeed(1f)
            sonic.setPitch(1f)
            vocoder.setSpeedPitch(params.speed, params.pitch)
        } else if (hqEnabled && !vocoder.usable) {
            // 还没 configure 或格式不支持：先让 Sonic 兜底保倍速/变调生效，
            // 声码器 configure 成功后经 onUsabilityChanged 自动切过去
            vocoder.setSpeedPitch(params.speed, params.pitch)
            sonic.setSpeed(params.speed)
            sonic.setPitch(params.pitch)
        } else {
            vocoder.setSpeedPitch(1f, 1f)
            sonic.setSpeed(params.speed)
            sonic.setPitch(params.pitch)
        }
    }
}

package com.yieyu.core.player.audio

import android.content.Context
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.common.audio.AudioProcessor
import com.yieyu.core.nativebridge.SpectrumAudioProcessor

/**
 * 把抽头塞进 ExoPlayer 的音频链路：重写 buildAudioSink，
 * 用带 AudioProcessorChain 的 DefaultAudioSink。
 */
class SpectrumRenderersFactory(
    context: Context,
    private val processor: SpectrumAudioProcessor,
    /**
     * 是否把频谱抽头插进音频链。
     *
     * 关掉时完全走系统默认 AudioSink —— 坤音就是这个做法（它根本没有自定义 RenderersFactory）。
     * 插了抽头以后"进度在走但没有声音"是音频处理器写坏时最典型的表现，
     * 所以这里留一个明确的开关：排查无声时先关掉，能出声就说明问题在抽头这一段。
     */
    private val enableAudioTap: Boolean = false,
    /** 升频处理器（可为 null）。放在抽头**之后**：先按源采样率做音效，再升频输出 */
    private val hires: HiresAudioProcessor? = null,
    /**
     * 自研处理器链（抽头/升频已在链内，尾部是静音跳过→Sonic→相位声码器）。
     * 非空时整链替换默认链：倍速/变调的高质量路由只能在链层做
     * （applyPlaybackParameters/getMediaDuration 都归链管）。
     * 高质量关时链行为与默认链逐项一致，排查无声仍可关抽头对比。
     */
    private val chain: YieyuAudioProcessorChain? = null,
) : DefaultRenderersFactory(context) {


    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink? {
        if (chain != null) {
            return DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(false)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessorChain(chain)
                .build()
        }
        if (!enableAudioTap && hires == null) {
            // 系统默认管线：不加任何 AudioProcessor。关抽头排查无声时升频仍应生效，
            // 不能被抽头开关绑死（排查变量要单一）。
            // 返回类型是可空的——Media3 的 buildAudioSink 在 Java 侧就是 platform type，
            // 父类允许返回 null 表示"不装音频渲染器"，这里如实透传。
            return super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)
        }
        // 用 setAudioProcessors 而不是 setAudioProcessorChain：前者保留 sink 的默认链路
        // （Sonic / SilenceSkipping 都在里面按默认方式装配），后者是整条链替换。
        // 这是 Yieyu-music-lxsp 里跑通的写法，我们照搬，不自己发明。
        return DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(false)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .setAudioProcessors(
                buildList<AudioProcessor> {
                    if (enableAudioTap) add(processor)
                    // 升频放在最后：音效仍按源采样率处理（省算力），输出率交给 sink。
                    // 注：链路是 PCM16，24bit 源会先截断到 16bit——Hi-Res 只升采样率，
                    // 界面文案需如实说明，不能宣称保位深。
                    if (hires != null) add(hires)
                }.toTypedArray(),
            )
            .build()

    }
}

package com.yieyu.core.player.audio

import android.content.Context
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.yieyu.core.nativebridge.SpectrumAudioProcessor

/**
 * 把抽头塞进 ExoPlayer 的音频链路：重写 buildAudioSink，
 * 用带 AudioProcessorChain 的 DefaultAudioSink。
 */
class SpectrumRenderersFactory(
    context: Context,
    private val processor: SpectrumAudioProcessor,
) : DefaultRenderersFactory(context) {

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink = DefaultAudioSink.Builder(context)
        // 必须是 PCM16：抽头要读 short 样本
        .setEnableFloatOutput(false)
        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
        .setAudioProcessorChain(
            DefaultAudioSink.DefaultAudioProcessorChain(processor),
        )
        .build()
}

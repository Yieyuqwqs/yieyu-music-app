package com.yieyu.core.player.audio

import com.yieyu.core.domain.util.finiteOrNull

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import com.yieyu.core.domain.model.PersonalHrtfDsp
import com.yieyu.core.domain.model.PersonalHrtfProfile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** 个人 HRTF（参数化近似）处理器：PCM16 编解码壳，DSP 内核在[PersonalHrtfDsp]（
 * 纯 Kotlin 可单测）。 */
class PersonalHrtfProcessor : BaseAudioProcessor() {

    @Volatile
    var active: Boolean = false
        private set

    @Volatile
    private var enabled: Boolean = false

    /** USB DAC 直通旁路：configure 返回 NOT_SET 整段跳过（切换时播放器 seek 重建管道） */
    @Volatile
    var bypass: Boolean = false

    @Volatile
    private var profile: PersonalHrtfProfile = PersonalHrtfProfile.GENERIC

    @Volatile
    private var azimuthRad: Float = 0f

    private var dsp: PersonalHrtfDsp? = null
    private var floatBuffer = FloatArray(0)
    private var leftover = ByteArray(0)

    /** UI/传感器线程调：档案与相对方位立即生效，内核逐块平滑系数 */
    fun setConfig(enabled: Boolean, profile: PersonalHrtfProfile, azimuthRad: Float) {
        this.enabled = enabled
        this.profile = profile.normalized()
        this.azimuthRad = azimuthRad
    }

    /** 真旁路：立体声 + 关闭时整段停用，sink 跳过 queueInput，
     * 默认关不再每块分配+拷贝。单声道保持激活做声道复制（configure 声明立体声输出，跳过会让下游误读格式）。 */
    override fun isActive(): Boolean =
        super.isActive() && active &&
            (inputAudioFormat.channelCount == 1 || (!bypass && enabled))

    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat,
    ): AudioProcessor.AudioFormat {
        leftover = ByteArray(0)
        active = !bypass &&
            inputAudioFormat.encoding == C.ENCODING_PCM_16BIT &&
            inputAudioFormat.channelCount in 1..2 &&
            inputAudioFormat.sampleRate > 0
        return active.takeIf { it }?.let {
            // 内核懒建：默认关时 configure 不建 DSP（queueInput 首次
            // 真正启用时补建）；已建的同采样率内核只清状态
            ensureDsp(inputAudioFormat.sampleRate)
            dsp?.reset()
            AudioProcessor.AudioFormat(
                inputAudioFormat.sampleRate,
                2,
                C.ENCODING_PCM_16BIT,
            )
        } ?: AudioProcessor.AudioFormat.NOT_SET
    }

    private var dspSampleRate: Int = 0

    override fun queueInput(inputBuffer: ByteBuffer) {
        // 旁路切换到管道重建之间：立体声逐字节直通，单声道等 seek 重建
        listOf(bypass && inputAudioFormat.channelCount == 2, !active)
            .takeIf { passthrough -> passthrough.any { it } }?.let {
                val out = replaceOutputBuffer(inputBuffer.remaining())
                out.put(inputBuffer)
                out.flip()
                return
            }
        val channels = inputAudioFormat.channelCount
        val frameBytes = 2 * channels
        val incoming = ByteArray(inputBuffer.remaining())
        inputBuffer.get(incoming)
        val joined = leftover.joinLeftover(incoming)
        val frames = joined.size / frameBytes
        leftover = joined.copyOfRange(frames * frameBytes, joined.size)

        // 关 + 立体声：逐字节直通（单声道要复制声道，走下面的转换）
        channels.takeIf { it == 2 && !enabled }?.let {
            val out = replaceOutputBuffer(frames * 4)
            out.put(joined, 0, frames * 4)
            out.flip()
            return
        }

        floatBuffer = floatBuffer.takeIf { it.size >= frames * 2 }
            ?: FloatArray(frames * 2)
        var offset = 0
        for (frame in 0 until frames) {
            val left = readShortLe(joined, offset).toFloat() / 32768f
            val right = readRightFloat(
                joined, offset, channels, left * 32768f,
            ) / 32768f
            offset += frameBytes
            floatBuffer[frame * 2] = left
            floatBuffer[frame * 2 + 1] = right
        }
        // 懒建补位：configure 时关着没建内核，中途开启在这里建一次
        ensureDsp(inputAudioFormat.sampleRate)
        dsp?.takeIf { enabled }?.let { kernel ->
            kernel.setConfig(true, profile, azimuthRad)
            kernel.process(floatBuffer, frames)
        }
        val out = replaceOutputBuffer(frames * 4)
        out.order(ByteOrder.LITTLE_ENDIAN)
        for (frame in 0 until frames) {
            out.putShort(clampShort(floatBuffer[frame * 2] * 32767f))
            out.putShort(clampShort(floatBuffer[frame * 2 + 1] * 32767f))
        }
        out.flip()
    }

    override fun onFlush() {
        leftover = ByteArray(0)
        dsp?.reset()
    }

    override fun onReset() {
        leftover = ByteArray(0)
        active = false
        dsp?.reset()
    }

    // 内核懒建唯一口径：启用且（未建或采样率变了）才建
    private fun ensureDsp(sampleRate: Int) {
        val stale = dsp?.takeIf { dspSampleRate != sampleRate }
        listOfNotNull(stale).takeIf {
            enabled && (dsp == null || it.isNotEmpty())
        }?.let {
            dsp = PersonalHrtfDsp(sampleRate)
            dspSampleRate = sampleRate
        }
    }

    private fun clampShort(value: Float): Short =
        value.finiteOrNull()
            ?.let { it.roundToInt().coerceIn(-32_768, 32_767).toShort() }
            ?: 0

}

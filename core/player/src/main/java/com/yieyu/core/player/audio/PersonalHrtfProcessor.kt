package com.yieyu.core.player.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import com.yieyu.core.domain.model.PersonalHrtfDsp
import com.yieyu.core.domain.model.PersonalHrtfProfile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * 个人 HRTF（参数化近似）处理器：PCM16 编解码壳，DSP 内核在
 * [PersonalHrtfDsp]（纯 Kotlin 可单测）。链内位置在空间声场定位之后：
 * 开着时 ITD/头影由它按头围模型独占（空间参数已剥离，见
 * HeadTrackingLogic.solveSpatialChain），耳廓凹陷随耳高移动。
 *
 * 关时立体声逐字节直通、零开销；开着但档案为通用参数时仍套用
 * 通用模型（A/B 的 B 侧），界面如实标注、不是直通冒充。
 * 只收 PCM16 1–2 声道，其它格式 NOT_SET 旁路，[active] 如实暴露。
 */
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

    /**
     * 真旁路：立体声 + 关闭时整段停用，sink 跳过 queueInput，
     * 默认关不再每块分配+拷贝。单声道保持激活做声道复制
     * （configure 声明立体声输出，跳过会让下游误读格式）。
     */
    override fun isActive(): Boolean {
        if (!super.isActive() || !active) return false
        if (inputAudioFormat.channelCount == 1) return true
        if (bypass) return false
        return enabled
    }

    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat,
    ): AudioProcessor.AudioFormat {
        leftover = ByteArray(0)
        if (bypass) {
            active = false
            return AudioProcessor.AudioFormat.NOT_SET
        }
        active = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT &&
            inputAudioFormat.channelCount in 1..2 &&
            inputAudioFormat.sampleRate > 0
        if (!active) return AudioProcessor.AudioFormat.NOT_SET
        // 内核懒建：默认关时 configure 不建 DSP（queueInput 首次
        // 真正启用时补建）；已建的同采样率内核只清状态
        if (enabled && (dsp == null || dspSampleRate != inputAudioFormat.sampleRate)) {
            dsp = PersonalHrtfDsp(inputAudioFormat.sampleRate)
            dspSampleRate = inputAudioFormat.sampleRate
        }
        dsp?.reset()
        return AudioProcessor.AudioFormat(
            inputAudioFormat.sampleRate,
            2,
            C.ENCODING_PCM_16BIT,
        )
    }

    private var dspSampleRate: Int = 0

    override fun queueInput(inputBuffer: ByteBuffer) {
        // 旁路切换到管道重建之间：立体声逐字节直通，单声道等 seek 重建
        if (bypass && inputAudioFormat.channelCount == 2) {
            val out = replaceOutputBuffer(inputBuffer.remaining())
            out.put(inputBuffer)
            out.flip()
            return
        }
        if (!active) {
            val out = replaceOutputBuffer(inputBuffer.remaining())
            out.put(inputBuffer)
            out.flip()
            return
        }
        val channels = inputAudioFormat.channelCount
        val frameBytes = 2 * channels
        val incoming = ByteArray(inputBuffer.remaining())
        inputBuffer.get(incoming)
        val joined = if (leftover.isEmpty()) incoming else leftover + incoming
        val frames = joined.size / frameBytes
        leftover = joined.copyOfRange(frames * frameBytes, joined.size)

        // 关 + 立体声：逐字节直通（单声道要复制声道，走下面的转换）
        if (!enabled && channels == 2) {
            val out = replaceOutputBuffer(frames * 4)
            out.put(joined, 0, frames * 4)
            out.flip()
            return
        }

        if (floatBuffer.size < frames * 2) floatBuffer = FloatArray(frames * 2)
        var offset = 0
        for (frame in 0 until frames) {
            val left = readShortLe(joined, offset).toFloat() / 32768f
            val right = if (channels == 2) {
                readShortLe(joined, offset + 2).toFloat() / 32768f
            } else {
                left
            }
            offset += frameBytes
            floatBuffer[frame * 2] = left
            floatBuffer[frame * 2 + 1] = right
        }
        // 懒建补位：configure 时关着没建内核，中途开启在这里建一次
        if (enabled && (dsp == null || dspSampleRate != inputAudioFormat.sampleRate)) {
            dsp = PersonalHrtfDsp(inputAudioFormat.sampleRate)
            dspSampleRate = inputAudioFormat.sampleRate
        }
        val kernel = dsp
        if (kernel != null && enabled) {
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

    private fun clampShort(value: Float): Short =
        if (value.isFinite()) {
            value.roundToInt().coerceIn(-32_768, 32_767).toShort()
        } else {
            0
        }

    private fun readShortLe(bytes: ByteArray, offset: Int): Short =
        ((bytes[offset].toInt() and 0xFF) or
            (bytes[offset + 1].toInt() shl 8)).toShort()
}

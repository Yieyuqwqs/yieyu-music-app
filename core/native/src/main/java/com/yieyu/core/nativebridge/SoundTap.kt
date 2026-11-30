package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/**
 * 音频抽头的抽象。
 *
 * 为什么要抽接口：处理器的行为必须能在**纯 JVM 单测**里验证
 * （"不碰样本时逐字节一致"这条硬保证），而真正的实现要 JNI + .so。
 * 有了接口，测试可以注入一个假实现，把 Android/JNI 全部挡在外面。
 */
interface SoundTap : Closeable {

    val isReady: Boolean

    /**
     * 音频线程调用：一次处理一块 PCM16。
     *
     * @return true 表示已在 [output] 写好等长样本；false 表示这条路不可用，
     *         调用方必须自己回退（绝不能被当作"处理成功但没数据"）
     */
    fun feed(
        input: ByteBuffer,
        inputOffset: Int,
        lengthBytes: Int,
        output: ByteBuffer,
        outputOffset: Int,
        gain: Float,
        applyGain: Boolean,
    ): Boolean

    /** UI 线程调用：取最新一帧频谱，返回写入的柱数；0 表示这帧没有新数据 */
    fun analyze(bins: FloatArray): Int

    /**
     * UI 线程调用：取一次假无损统计（内部会补做 FFT，别在音频线程调）。
     * 默认 null = 这个抽头没有鉴别器；调用方必须如实处理，不能当成"真无损"。
     */
    fun pollLossless(): LosslessReport? = null

    /** 切歌时清空鉴别统计。默认空实现 */
    fun resetLossless() {
    }

    /**
     * 设置 31 段 EQ（P2-①）。enabled = false 时必须回到逐字节透传。
     * 默认空实现：假实现（单测）可以不关心 EQ。
     */
    fun setEq(enabled: Boolean, bands: Int, gainsDb: FloatArray) {
        // 默认空实现：假抽头（纯 JVM 测试）不需要它
    }

    /**
     * 挂上/摘掉"味精"（黑胶、胆机）。enabled=false 时必须完全旁路。
     * 默认空实现，假抽头忽略即可。
     */
    fun setVinyl(enabled: Boolean, amount: Float, tube: Boolean, noise: Boolean, wow: Boolean) {
    }

    /** 环绕：mode 0=关 1=声场 2=沉浸 3=旋转 */
    fun setSurround(mode: Int, amount: Float, speedHz: Float) {
    }

    /** 混响：preset 0=关 1=电话 2=教室 3=大厅 4=电影院 5=卫生间 */
    fun setReverb(preset: Int, wet: Float) {
    }

    /** 干/湿双音量（原声 / 效果）。默认什么都不做，只有真会话实现它 */
    fun setReverbMix(dry: Float, wetGain: Float) {
    }

    /** 装载脉冲响应；返回 false 表示这轮没有真 IR（混响会回退算法内核） */
    fun loadIr(wav: ByteArray): Boolean = false

    /**
     * 头追空间音频（HRTF 双耳渲染）。
     * @return true = 真的可用；false = 这轮不可用（没链上 Steam Audio SDK），
     *         调用方必须如实显示"不可用"，不要假装打开。
     */
    fun setHrtf(enabled: Boolean): Boolean = false

    /** 头部朝向：右(3)+上(3)+前(3)；不可用时是空操作 */
    fun setHrtfListener(values: FloatArray) {
    }




    /**
     * 取处理耗时统计；假抽头（纯 JVM 测试）返回 null。
     * 自检报告靠它回答"真实播放时会不会 underrun"。
     */
    fun timing(): NativeAudioSession.Timing? = null

}

/**
 * 真正的实现：C 侧会话（audio_session.cpp）。
 *
 * 关键点：音频线程上只做 memcpy + 环形缓冲入队（见 yieyu_process_block），
 * **FFT 不在音频线程上跑** —— 这一点是照抄老项目 VisualizerTap 的做法。
 */
class NativeSoundTap(
    sampleRate: Int,
    channels: Int,
) : SoundTap {

    private val session = NativeAudioSession(
        sampleRate = sampleRate,
        channels = channels,
        fftSize = NativeAudioBridge.FFT_SIZE,
        binCount = NativeAudioBridge.BIN_COUNT,
    )

    override val isReady: Boolean get() = session.isReady

    override fun feed(
        input: ByteBuffer,
        inputOffset: Int,
        lengthBytes: Int,
        output: ByteBuffer,
        outputOffset: Int,
        gain: Float,
        applyGain: Boolean,
    ): Boolean = session.feed(
        input = input,
        inputOffset = inputOffset,
        lengthBytes = lengthBytes,
        output = output,
        outputOffset = outputOffset,
        gain = gain,
        applyGain = applyGain,
    ) != null

    override fun analyze(bins: FloatArray): Int = session.analyze(bins)

    override fun pollLossless(): LosslessReport? = session.pollLossless()

    override fun resetLossless() {
        session.resetLossless()
    }

    override fun setEq(enabled: Boolean, bands: Int, gainsDb: FloatArray) {
        session.setEq(enabled = enabled, bands = bands, gainsDb = gainsDb)
    }

    override fun setVinyl(enabled: Boolean, amount: Float, tube: Boolean, noise: Boolean, wow: Boolean) {
        session.setVinyl(enabled = enabled, amount = amount, tube = tube, noise = noise, wow = wow)
    }

    override fun timing(): NativeAudioSession.Timing? = session.timing()

    override fun setSurround(mode: Int, amount: Float, speedHz: Float) {
        session.setSurround(mode, amount, speedHz)
    }

    override fun setReverb(preset: Int, wet: Float) {
        session.setReverb(preset, wet)
    }

    override fun setReverbMix(dry: Float, wetGain: Float) {
        session.setReverbMix(dry, wetGain)
    }

    override fun loadIr(wav: ByteArray): Boolean = session.loadIr(wav)

    override fun setHrtf(enabled: Boolean): Boolean = session.setHrtf(enabled)

    override fun setHrtfListener(values: FloatArray) = session.setHrtfListener(values)





    override fun close() {
        session.close()
    }
}

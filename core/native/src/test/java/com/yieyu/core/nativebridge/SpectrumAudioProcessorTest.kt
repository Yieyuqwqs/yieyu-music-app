package com.yieyu.core.nativebridge

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 频谱抽头的"不吃声音"证明。
 *
 * 上一轮真机出现「进度在走、没有声音」，抽头是头号嫌疑人。这类 bug 靠听是听不出来的
 * （你已经不是在听歌，是在做实验），所以这里用纯 JVM 单测把最关键的不变量钉死：
 *
 * **增益为 1 时，输出字节必须与输入字节完全一致。**
 *
 * 只要这条成立，抽头就不可能把声音弄没——它只是在中间多看一眼。
 * JNI 在 JVM 上没有实现，所以 C 侧的增益与 FFT 通过构造参数注入假实现。
 */
class SpectrumAudioProcessorTest {

    private val pcm16Stereo = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT)

    private fun processor(
        clock: () -> Long = { 0L },
        onSpectrum: (FloatArray) -> Unit = {},
        gainApplier: (ShortArray, Int, Float) -> Unit = { _, _, _ -> },
        gainSoftApplier: (ShortArray, Int, Float) -> Unit = { _, _, _ -> },
        analyzer: (ShortArray, Int, Int, FloatArray) -> Int = { _, _, _, _ -> 0 },
        allowSampleModification: Boolean = false,
    ) = SpectrumAudioProcessor(
        binCount = 32,
        analysisIntervalMs = 50L,
        onSpectrum = onSpectrum,
        clock = clock,
        gainApplier = gainApplier,
        gainSoftApplier = gainSoftApplier,
        spectrumAnalyzer = analyzer,
        allowSampleModification = allowSampleModification,
    )

    /** 造一段 PCM16 小端字节（-32768..32767 的锯齿，保证每个 sample 都不同） */
    private fun pcmBytes(samples: Int): ByteArray {
        val shorts = ShortArray(samples) { (it * 137 % 32_767 - 16_384).toShort() }
        val bytes = ByteArray(samples * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)
        return bytes
    }

    private fun inputBuffer(bytes: ByteArray): ByteBuffer =
        ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(bytes)
            flip()
        }

    /**
     * `configure()` 只是登记待配置格式，**`onConfigure` 真正在 `flush()` 里执行**。
     *
     * 这是 Media3 AudioProcessor 的契约（真实播放时默认音频 sink 会自己 configure + flush，
     * 所以线上没暴露出来）。第一版测试漏了 flush，格式一直是 NOT_SET，
     * 于是全部走旁路分支，两个断言都拿到 0 —— 这个坑值得留在这里。
     */
    private fun configureAndFlush(
        processor: SpectrumAudioProcessor,
        format: AudioProcessor.AudioFormat = pcm16Stereo,
    ) {
        processor.configure(format)
        processor.flush()
    }

    private fun drain(processor: SpectrumAudioProcessor): ByteArray {
        val output = processor.getOutput()
        val result = ByteArray(output.remaining())
        output.get(result)
        return result
    }

    @Test
    fun configureWithPcm16_activatesProcessor() {
        val p = processor()
        configureAndFlush(p)
        assertTrue("PCM16 必须激活抽头，否则频谱永远没有数据", p.isActive)
    }

    @Test
    fun configureWithFloat_passesThroughInactive() {
        val p = processor()
        configureAndFlush(p, AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
        assertFalse("非 PCM16 不能激活，必须旁路", p.isActive)
    }

    @Test
    fun gainOfOne_outputIsByteIdenticalToInput() {
        val p = processor()
        configureAndFlush(p)
        val input = pcmBytes(256)
        p.queueInput(inputBuffer(input))
        assertArrayEquals("增益为 1 时抽头必须原样透传", input, drain(p))
    }

    @Test
    fun consecutiveBuffers_areAllByteIdentical() {
        // 连续多块很关键：内部 scratch/bytes 缓冲会被复用，复用算错就会从第二块开始走音
        val p = processor()
        configureAndFlush(p)
        repeat(4) { round ->
            val input = pcmBytes(128 + round * 64)
            p.queueInput(inputBuffer(input))
            assertArrayEquals("第 ${round + 1} 块透传不一致", input, drain(p))
        }
    }

    @Test
    fun oddBufferLength_isNotDroppedSilently() {
        // 单声道 + 长度不整（Media3 理论上不会给奇数长度，但绝不能因此吞掉数据）
        val p = processor()
        configureAndFlush(p, AudioProcessor.AudioFormat(44_100, 1, C.ENCODING_PCM_16BIT))
        val input = pcmBytes(64)
        p.queueInput(inputBuffer(input))
        assertEquals(input.size, drain(p).size)
    }

    @Test
    fun gainAboveOne_callsSoftLimiterInsteadOfHardClamp() {
        var soft = 0
        var hard = 0
        val p = processor(
            gainApplier = { _, _, _ -> hard++ },
            gainSoftApplier = { _, _, _ -> soft++ },
            allowSampleModification = true,
        )
        configureAndFlush(p)
        p.gain = 1.5f
        val input = pcmBytes(64)
        p.queueInput(inputBuffer(input))
        assertEquals("放大必须走软限幅", 1, soft)
        assertEquals("放大不该走硬限幅", 0, hard)
        // 假实现不改数据，所以依旧应该逐字节相等
        assertArrayEquals(input, drain(p))
    }

    @Test
    fun gainZero_withoutModificationPermission_staysByteIdentical() {
        // 这就是真机上"加抽头就没声音"的机制：增益若是 0，每个样本都会被乘成 0。
        // 现在的契约是——不允许改样本时，无论 gain 是多少，输出必须与输入完全一致。
        val p = processor()
        configureAndFlush(p)
        p.gain = 0f
        val input = pcmBytes(128)
        p.queueInput(inputBuffer(input))
        assertArrayEquals("默认模式下抽头不得改动任何样本", input, drain(p))
    }

    @Test
    fun gainZero_withModification_isClampedInsteadOfSilencing() {
        var applied = -1f
        val p = processor(
            gainApplier = { _, _, value -> applied = value },
            allowSampleModification = true,
        )
        configureAndFlush(p)
        p.gain = 0f
        p.queueInput(inputBuffer(pcmBytes(64)))
        assertEquals(
            "0 增益必须被夹到最小值，否则整首歌会被乘成静音",
            SpectrumAudioProcessor.MIN_GAIN,
            applied,
            0.0001f,
        )
    }

    @Test
    fun analyzerFailure_degradesToPassThroughInsteadOfKillingAudio() {
        var calls = 0
        val p = processor(
            // clock 走起来，保证第一次就会触发分析
            clock = { 1_000L },
            analyzer = { _, _, _, _ ->
                calls++
                throw IllegalStateException("模拟可视化炸了")
            },
        )
        configureAndFlush(p)

        // 第一块：分析抛异常 → 这一块按设计被丢弃（宁可丢几毫秒也不冒噪声风险）
        p.queueInput(inputBuffer(pcmBytes(64)))
        assertEquals(1, calls)

        // 之后所有块都必须原样透传，且不再调用分析
        val after = pcmBytes(96)
        p.queueInput(inputBuffer(after))
        assertArrayEquals("保险丝应该让抽头退化为纯透传", after, drain(p))
        assertEquals("保险丝生效后不该再调用分析", 1, calls)
    }
}

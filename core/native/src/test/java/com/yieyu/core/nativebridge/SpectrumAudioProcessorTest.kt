package com.yieyu.core.nativebridge

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 频谱抽头的"不吃声音"证明（第三版）。
 *
 * 抽头的真实实现要 JNI + .so，所以在纯 JVM 里用假实现替换，
 * 只验证处理器本身的契约——这些契约错了，真机上就是"有进度、没声音"：
 *
 * 1. 抽头可用 → 由抽头写输出，且输入必须被消费
 * 2. 抽头不可用 / 未配置 → **Kotlin 侧字节直传**，输出必须与输入逐字节一致
 * 3. 抽头抛异常 → 熔断并回退，之后不再调用抽头
 * 4. 默认不允许改样本（applyGain=false）
 * 5. 没有抽头时 analyze 返回 0，不抛异常
 */
class SpectrumAudioProcessorTest {

    private val pcm16Stereo = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT)

    private class FakeTap(
        override val isReady: Boolean = true,
        private val throwOnFeed: Boolean = false,
    ) : SoundTap {
        var feedCalls = 0
        var lastApplyGain: Boolean? = null
        var eqCalls = 0
        var lastEqEnabled: Boolean? = null
        var lastEqGains: FloatArray? = null

        override fun setEq(enabled: Boolean, bands: Int, gainsDb: FloatArray) {
            eqCalls++
            lastEqEnabled = enabled
            lastEqGains = gainsDb
        }

        override fun feed(
            input: ByteBuffer,
            inputOffset: Int,
            lengthBytes: Int,
            output: ByteBuffer,
            outputOffset: Int,
            gain: Float,
            applyGain: Boolean,
        ): Boolean {
            feedCalls++
            lastApplyGain = applyGain
            if (throwOnFeed) throw IllegalStateException("模拟抽头爆炸")
            val source = input.duplicate()
            source.position(inputOffset)
            source.limit(inputOffset + lengthBytes)
            val target = output.duplicate()
            target.position(outputOffset)
            target.put(source)
            return true
        }

        override fun analyze(bins: FloatArray): Int = 0

        override fun close() = Unit
    }

    private fun processor(tap: SoundTap?): SpectrumAudioProcessor =
        SpectrumAudioProcessor(tapFactory = { _, _ -> tap })

    private fun configureAndFlush(
        processor: SpectrumAudioProcessor,
        format: AudioProcessor.AudioFormat = pcm16Stereo,
    ) {
        // Media3 契约：configure 只是登记格式，onConfigure 在 flush 时才执行
        processor.configure(format)
        processor.flush()
    }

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

    private fun drain(processor: SpectrumAudioProcessor): ByteArray {
        val output = processor.getOutput()
        val result = ByteArray(output.remaining())
        output.get(result)
        return result
    }

    @Test
    fun whenTapReady_itWritesOutputAndConsumesInput() {
        val tap = FakeTap()
        val processor = processor(tap)
        configureAndFlush(processor)
        assertTrue("PCM16 必须激活", processor.isActive)

        val input = pcmBytes(256)
        val buffer = inputBuffer(input)
        processor.queueInput(buffer)
        assertEquals("输入必须被消费", 0, buffer.remaining())
        assertEquals(1, tap.feedCalls)
        assertArrayEquals(input, drain(processor))
    }

    @Test
    fun whenTapNotReady_fallsBackToKotlinByteCopy() {
        val tap = FakeTap(isReady = false)
        val processor = processor(tap)
        configureAndFlush(processor)
        val input = pcmBytes(128)
        processor.queueInput(inputBuffer(input))
        assertEquals("抽头不可用时不该被调用", 0, tap.feedCalls)
        assertArrayEquals("回退路径必须逐字节一致", input, drain(processor))
    }

    @Test
    fun whenTapThrows_itFusesAndStopsCallingTap() {
        val tap = FakeTap(throwOnFeed = true)
        val processor = processor(tap)
        configureAndFlush(processor)

        val first = pcmBytes(64)
        processor.queueInput(inputBuffer(first))
        val afterFirst = drain(processor)
        // 第一次抛异常：这一块可能没有输出，但绝不能崩
        assertNotNull(afterFirst)

        val second = pcmBytes(96)
        processor.queueInput(inputBuffer(second))
        assertEquals("熔断后不应再调用抽头", 1, tap.feedCalls)
        assertArrayEquals("熔断后必须逐字节直传", second, drain(processor))
    }

    @Test
    fun noTap_passesThroughByteIdentical() {
        val processor = processor(null)
        configureAndFlush(processor)
        repeat(3) { round ->
            val input = pcmBytes(100 + round * 40)
            processor.queueInput(inputBuffer(input))
            assertArrayEquals("第 ${round + 1} 块不一致", input, drain(processor))
        }
    }

    @Test
    fun notConfigured_stillPassesThrough() {
        val processor = processor(FakeTap())
        // 故意不 configure/flush：format 还是 NOT_SET
        val input = pcmBytes(64)
        processor.queueInput(inputBuffer(input))
        assertArrayEquals(input, drain(processor))
    }

    @Test
    fun defaultDoesNotAllowSampleModification() {
        val tap = FakeTap()
        val processor = processor(tap)
        configureAndFlush(processor)
        processor.gain = 2f
        processor.queueInput(inputBuffer(pcmBytes(64)))
        assertEquals("默认必须只读不改", false, tap.lastApplyGain)
    }

    @Test
    fun analyzeWithoutTap_returnsZero() {
        val processor = processor(null)
        configureAndFlush(processor)
        assertEquals(0, processor.analyze(FloatArray(32)))
    }

    @Test
    fun floatFormat_isBypassed() {
        val tap = FakeTap()
        val processor = processor(tap)
        configureAndFlush(processor, AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
        assertFalse("非 PCM16 不能激活", processor.isActive)
        assertEquals("旁路时不该调用抽头", 0, tap.feedCalls)
    }

    @Test
    fun eqSettings_areForwardedToTap() {
        val tap = FakeTap()
        val processor = processor(tap)
        val gains = FloatArray(31)
        gains[17] = 6f

        // 配置前设置：抽头建好后必须补发，否则要等用户再拖一次滑块才生效
        processor.setEq(true, gains)
        configureAndFlush(processor)
        assertEquals("configure 后应补发一次 EQ", 1, tap.eqCalls)
        assertEquals(true, tap.lastEqEnabled)
        assertEquals(6f, tap.lastEqGains!![17], 0.001f)

        // 配置后再设置：应立即下发
        processor.setEq(false, FloatArray(31))
        assertEquals("再次设置应立即下发", 2, tap.eqCalls)
        assertEquals(false, tap.lastEqEnabled)
    }

}

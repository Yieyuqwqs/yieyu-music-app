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
        var vinylCalls = 0
        var closed = false
        var flushCalls = 0
        var hrtfCalls = 0
        var lastHrtfEnabled: Boolean? = null
        var hrtfResult = true
        var listenerCalls = 0
        var failFeedTimes = 0
        var throwOnSetEq = false
        var throwOnAnalyze = false
        var analyzeCalls = 0
        var analyzeBinsToWrite = 0

        override fun setEq(enabled: Boolean, bands: Int, gainsDb: FloatArray): Boolean {
            eqCalls++
            lastEqEnabled = enabled
            lastEqGains = gainsDb
            if (throwOnSetEq) throw IllegalStateException("模拟 setEq 爆炸")
            return true
        }

        override fun setVinyl(
            enabled: Boolean,
            amount: Float,
            tube: Boolean,
            noise: Boolean,
            wow: Boolean,
        ): Boolean {
            vinylCalls++
            return true
        }

        override fun setHrtf(enabled: Boolean): Boolean {
            hrtfCalls++
            lastHrtfEnabled = enabled
            return enabled && hrtfResult
        }

        override fun setHrtfListener(values: FloatArray): Boolean {
            listenerCalls++
            return true
        }

        override fun flush(): Boolean {
            flushCalls++
            return true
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
            if (failFeedTimes > 0) {
                failFeedTimes--
                return false
            }
            val source = input.duplicate()
            source.position(inputOffset)
            source.limit(inputOffset + lengthBytes)
            val target = output.duplicate()
            target.position(outputOffset)
            target.put(source)
            return true
        }

        override fun analyze(bins: FloatArray): Int {
            analyzeCalls++
            if (throwOnAnalyze) throw IllegalStateException("模拟 analyze 爆炸")
            val written = minOf(analyzeBinsToWrite, bins.size)
            for (i in 0 until written) bins[i] = 0.5f
            return written
        }

        override fun close() {
            closed = true
        }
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
    fun floatFormat_isProcessedThroughPcm16Chain() {
        // 语义变化（本批）：Float 不再旁路——转 PCM16 走同一条效果链再转回，
        // 否则解码器输出 Float 的曲目 EQ/混响整链失效。量化误差 ≤1 LSB。
        val tap = FakeTap()
        val processor = processor(tap)
        configureAndFlush(processor, AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
        assertTrue("Float 必须激活效果链", processor.isActive)

        val samples = floatArrayOf(0.5f, -0.5f, 1.0f, -1.0f, 0f, 0.25f)
        val bytes = ByteArray(samples.size * 4)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().put(samples)
        val buffer = inputBuffer(bytes)
        processor.queueInput(buffer)
        assertEquals("输入必须被消费", 0, buffer.remaining())
        assertEquals("Float 应经抽头处理", 1, tap.feedCalls)

        val out = ByteBuffer.wrap(drain(processor)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(samples.size * 4, out.remaining())
        for (expected in samples) {
            assertEquals(expected, out.getFloat(), 1f / 32768f)
        }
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


    @Test
    fun gain_isSanitized() {
        val processor = processor(FakeTap())
        processor.gain = Float.NaN
        assertEquals(1f, processor.gain, 0.001f)
        processor.gain = Float.POSITIVE_INFINITY
        assertEquals(1f, processor.gain, 0.001f)
        processor.gain = 0f
        assertEquals(SpectrumAudioProcessor.MIN_GAIN, processor.gain, 0.001f)
        processor.gain = -5f
        assertEquals(SpectrumAudioProcessor.MIN_GAIN, processor.gain, 0.001f)
        processor.gain = 100f
        assertEquals(SpectrumAudioProcessor.MAX_GAIN, processor.gain, 0.001f)
    }

    @Test
    fun transientFeedFailures_recoverAndDoNotFuse() {
        val tap = FakeTap().apply { failFeedTimes = 2 }
        val processor = processor(tap)
        configureAndFlush(processor)
        repeat(3) {
            val input = pcmBytes(64)
            processor.queueInput(inputBuffer(input))
            assertArrayEquals(input, drain(processor))
        }
        assertEquals("瞬时失败后应继续尝试抽头（未熔断）", 3, tap.feedCalls)
    }

    @Test
    fun repeatedFeedFailures_fuse_thenConfigureResets() {
        val badTap = FakeTap().apply { failFeedTimes = 100 }
        val goodTap = FakeTap()
        val taps = ArrayDeque(listOf<SoundTap>(badTap, goodTap))
        val processor = SpectrumAudioProcessor(tapFactory = { _, _ -> taps.removeFirst() })
        configureAndFlush(processor)
        repeat(3) {
            val input = pcmBytes(64)
            processor.queueInput(inputBuffer(input))
            assertArrayEquals(input, drain(processor))
        }
        val input = pcmBytes(64)
        processor.queueInput(inputBuffer(input))
        assertEquals("熔断后不再调用抽头", 3, badTap.feedCalls)
        assertArrayEquals(input, drain(processor))

        // 换采样率重新 configure（新 tap）应清除熔断
        configureAndFlush(processor, AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        val next = pcmBytes(64)
        processor.queueInput(inputBuffer(next))
        assertEquals(1, goodTap.feedCalls)
        assertArrayEquals(next, drain(processor))
    }

    @Test
    fun unsupportedFormat_closesOldTapAndDetachesIt() {
        val tap = FakeTap()
        val processor = processor(tap)
        configureAndFlush(processor)

        // Float/24bit 本批已支持（转 PCM16 处理）；用真不支持的 8bit 验证关闭语义
        configureAndFlush(
            processor,
            AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_8BIT),
        )
        assertTrue("不支持格式必须关旧 tap", tap.closed)
        assertFalse("不支持格式不能激活处理器", processor.isActive)
        val eqCallsBefore = tap.eqCalls
        processor.setEq(true, FloatArray(31))
        assertEquals("旧 tap 不应再被 setter 误用", eqCallsBefore, tap.eqCalls)
    }

    @Test
    fun hrtf_isReplayedOnConfigure() {
        val tap = FakeTap()
        val processor = processor(tap)
        // 配置前请求 HRTF：没有 tap 时返回 false，但请求要记住
        assertFalse(processor.setHrtf(true))
        processor.setHrtfListener(FloatArray(9) { 0.1f })
        configureAndFlush(processor)
        assertEquals("configure 时应重放 setHrtf(true)", true, tap.lastHrtfEnabled)
        assertTrue(processor.hrtfAvailable)
        assertEquals("configure 时应重放 listener", 1, tap.listenerCalls)
    }

    @Test
    fun hrtfListener_shortArrayIsRejected() {
        val tap = FakeTap()
        val processor = processor(tap)
        configureAndFlush(processor)
        assertTrue(processor.setHrtf(true))
        processor.setHrtfListener(FloatArray(3))
        assertEquals("少于 9 个值不许补零发送", 0, tap.listenerCalls)
        processor.setHrtfListener(FloatArray(9) { Float.NaN })
        assertEquals("含 NaN 的朝向不许发送", 0, tap.listenerCalls)
    }

    @Test
    fun setterException_isIsolatedDuringConfigureReplay() {
        val tap = FakeTap().apply { throwOnSetEq = true }
        val processor = processor(tap)
        // setEq 重放抛异常不能穿出 configure，且后续 setter 仍要下发
        configureAndFlush(processor)
        assertTrue("后续 setter 应继续下发", tap.vinylCalls > 0)
        val input = pcmBytes(64)
        processor.queueInput(inputBuffer(input))
        assertArrayEquals(input, drain(processor))
    }

    @Test
    fun analyze_clearsTailAndFusesAfterRepeatedFailures() {
        val tap = FakeTap().apply { analyzeBinsToWrite = 2 }
        val processor = processor(tap)
        configureAndFlush(processor)
        val bins = FloatArray(8) { 9f }
        assertEquals(2, processor.analyze(bins))
        assertEquals(0.5f, bins[0], 0.001f)
        assertEquals("尾部旧值必须清零", 0f, bins[7], 0.001f)

        tap.throwOnAnalyze = true
        repeat(3) { assertEquals(0, processor.analyze(bins)) }
        val callsBefore = tap.analyzeCalls
        assertEquals(0, processor.analyze(bins))
        assertEquals("分析熔断后不再重复抛", callsBefore, tap.analyzeCalls)
    }

    @Test
    fun flush_forwardsToTap() {
        val tap = FakeTap()
        val processor = processor(tap)
        configureAndFlush(processor)
        // 默认全关：没有效果尾巴可清，不重建 native 会话（零阻塞）
        val before = tap.flushCalls
        processor.flush()
        assertEquals("默认全关 flush 不应转发 tap.flush", before, tap.flushCalls)
        // 开过效果后 flush 必须转发，清尾巴/闩锁内核
        processor.setVinyl(true, 0.5f, tube = true, noise = true, wow = true)
        processor.flush()
        assertTrue("有效果时 onFlush 应转发 tap.flush", tap.flushCalls > before)
    }

    @Test
    fun nanParameters_fallBackToDefaults() {
        val tap = FakeTap()
        val processor = processor(tap)
        configureAndFlush(processor)
        // 不应抛异常，NaN 在门面层回退默认后下发
        processor.setVinyl(true, Float.NaN, tube = true, noise = true, wow = true)
        processor.setSurround(1, Float.NaN, Float.NaN)
        processor.setReverb(3, Float.NaN)
        processor.setReverbMix(Float.NaN, Float.POSITIVE_INFINITY)
        processor.setEq(true, floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY))
        assertEquals(0f, tap.lastEqGains!![0], 0.001f)
        assertEquals(0f, tap.lastEqGains!![1], 0.001f)
    }
}
